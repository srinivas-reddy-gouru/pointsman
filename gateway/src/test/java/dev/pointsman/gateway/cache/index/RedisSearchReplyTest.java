package dev.pointsman.gateway.cache.index;

import io.lettuce.core.RedisException;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.ComplexData;
import io.lettuce.core.protocol.RedisStateMachine;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisSearchReplyTest {
    private static ComplexData decode(String wire, boolean fragmented) {
        var output = RedisSearchReply.output(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
        var machine = new RedisStateMachine();
        var buffer = Unpooled.buffer();
        try {
            byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
            boolean complete = false;
            if (fragmented) {
                for (int i = 0; i < bytes.length; i++) {
                    buffer.writeByte(bytes[i]);
                    complete = machine.decode(buffer, output, e -> { throw new AssertionError(e); });
                    assertThat(complete).isEqualTo(i == bytes.length - 1);
                }
            } else {
                buffer.writeBytes(bytes);
                complete = machine.decode(buffer, output, e -> { throw new AssertionError(e); });
            }
            assertThat(complete).isTrue();
            assertThat(buffer.readableBytes()).isZero();
            return output.get();
        } finally {
            buffer.release();
            machine.close();
        }
    }

    private static RedisSearchReply parse(String wire) {
        return RedisSearchReply.parse(decode(wire, false));
    }

    private static String bulk(String text) {
        return "$" + text.getBytes(StandardCharsets.UTF_8).length + "\r\n" + text + "\r\n";
    }

    private static String fields(String distance) {
        return "%2\r\n" + bulk("vec_score") + bulk(distance) + bulk("meta") + bulk("{}");
    }

    private static String row(String id, String attributes) {
        return "%3\r\n+id\r\n" + bulk(id) + "+extra_attributes\r\n" + attributes + "+values\r\n*0\r\n";
    }

    private static String reply(long count, String... rows) {
        return "%3\r\n+total_results\r\n:" + count + "\r\n+results\r\n*" + rows.length
                + "\r\n" + String.join("", rows) + "+warning\r\n*0\r\n";
    }

    private static String captured() throws Exception {
        try (var in = RedisSearchReplyTest.class.getResourceAsStream("/redis/search-expired-resp3.resp.b64")) {
            assertThat(in).isNotNull();
            return new String(java.util.Base64.getMimeDecoder().decode(in.readAllBytes()), StandardCharsets.UTF_8);
        }
    }

    @Test
    void capturedRedisReplyKeepsAllFourValidSiblings() throws Exception {
        var result = parse(captured());
        assertThat(result.count()).isEqualTo(5); // Redis's count includes the expired row.
        assertThat(result.documents()).extracting(d -> d.id().substring(d.id().lastIndexOf(':') + 1))
                .containsExactly("exp1870", "exp1959", "exp614", "exp838");
        assertThat(result.documents().getFirst().metadata()).isEqualTo("{\"id\":\"exp1870\"}");
    }

    @Test
    void explicitNullDocumentDoesNotDiscardValidNeighbours() {
        var result = parse(reply(3, row("first", fields("0.1")), row("expired", "_\r\n"),
                row("neighbour", fields("0.2"))));
        assertThat(result.documents()).extracting(RedisSearchReply.Document::id)
                .containsExactly("first", "neighbour");
    }

    @Test
    void resp2NullArraysAndBulkNullsKeepFollowingRowsAligned() {
        for (String missing : new String[] {"*-1\r\n", "$-1\r\n"}) {
            var result = parse("*5\r\n:2\r\n" + bulk("expired") + missing + bulk("live")
                    + "*4\r\n" + bulk("vec_score") + bulk("0.1") + bulk("meta") + bulk("{}"));
            assertThat(result.documents()).extracting(RedisSearchReply.Document::id).containsExactly("live");
        }
    }

    @Test
    void nullFieldDoesNotShiftTheNextKeyOrBecomeAHealthyMiss() {
        String wire = reply(1, row("live", "%2\r\n" + bulk("meta") + "_\r\n"
                + bulk("vec_score") + bulk("0.1")));
        assertThatThrownBy(() -> parse(wire)).isInstanceOf(RedisException.class)
                .hasMessageContaining("missing or non-text field");
    }

    @Test
    void unexpectedShapesAndMissingRequiredFieldsAreErrors() {
        for (String wire : new String[] {"_\r\n", "*0\r\n", "%0\r\n",
                reply(1, row("id", bulk("not a map"))),
                reply(1, "%1\r\n+id\r\n" + bulk("id")),
                reply(1, row("id", "%1\r\n" + bulk("meta") + bulk("{}")))}) {
            assertThatThrownBy(() -> parse(wire)).isInstanceOf(RedisException.class);
        }
    }

    @Test
    void invalidAndNonFiniteDistancesAreErrors() {
        for (String score : new String[] {"NaN", "Infinity", "-Infinity", "not-a-number"}) {
            assertThatThrownBy(() -> parse(reply(1, row("id", fields(score)))))
                    .isInstanceOf(RedisException.class);
        }
    }

    @Test
    void emptyAndCountOnlyRepliesWorkInBothProtocols() {
        for (long count : new long[] {0, 123}) {
            for (String wire : new String[] {reply(count), "*1\r\n:" + count + "\r\n"}) {
                var result = parse(wire);
                assertThat(result.count()).isEqualTo(count);
                assertThat(result.documents()).isEmpty();
            }
        }
    }

    @Test
    void serverWarningCannotTurnAPartialResultIntoAHealthyMiss() {
        String wire = reply(0).replace("+warning\r\n*0\r\n", "+warning\r\n*1\r\n" + bulk("Timeout limit"));
        assertThatThrownBy(() -> parse(wire)).isInstanceOf(RedisException.class)
                .hasMessageContaining("search warnings");
    }

    @Test
    void fragmentedCapturedReplyHasTheSameResult() throws Exception {
        assertThat(RedisSearchReply.parse(decode(captured(), true))).isEqualTo(parse(captured()));
    }

    @Test
    void impossibleCountsAreErrors() {
        for (String wire : new String[] {reply(-1), reply(0, row("live", fields("0.1")))}) {
            assertThatThrownBy(() -> parse(wire)).isInstanceOf(RedisException.class);
        }
    }
}
