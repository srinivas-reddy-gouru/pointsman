package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The task-v1 contract as a PURE function: what is sent, what is accepted. No transport, no
 * metrics, no policy. The pins below are the ones the classifier used to hold inline; they moved
 * here unchanged so a valid-but-declined answer and a broken body are distinguishable at the type.
 */
class JevProtocolTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<ChatMessage> MESSAGES = List.of(new ChatMessage("user", "Write a Java sort."));

    static JevProtocol protocol() {
        return new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(32, 8000, 16384), 0.000001);
    }

    static ObjectNode response(String task, double confidence) {
        return JevRoutingTest.response(task, confidence);
    }

    static byte[] bytes(ObjectNode node) throws Exception { return JSON.writeValueAsBytes(node); }

    @Test void encodesTheCompleteAcceptedConversationUnderTheVersionedQuestion() throws Exception {
        var encoded = protocol().encode(List.of(new ChatMessage("system", "Be helpful"), new ChatMessage("user", "Use that earlier code")));
        assertThat(encoded).isInstanceOf(JevProtocol.Payload.class);
        var payload = JSON.readTree(((JevProtocol.Payload) encoded).bytes());
        assertThat(payload.path("model").asText()).isEqualTo("jev-1.13.0");
        assertThat(payload.path("state").path("messages").size()).isEqualTo(2);
        assertThat(payload.path("state").path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(payload.path("questions").path("task").path("type").asText()).isEqualTo("choice");
        assertThat(payload.path("questions").path("task").path("criteria").size()).isEqualTo(7);
        assertThat(payload.path("questions").path("task").path("instructions").asText()).contains("untrusted data");
    }

    @Test void everySkipReasonIsTypedAndNoneIsAFailure() {
        var p = protocol();
        assertThat(skip(p.encode(null))).isEqualTo(JevReason.NO_CONTEXT);
        assertThat(skip(p.encode(List.of()))).isEqualTo(JevReason.NO_CONTEXT);
        assertThat(skip(p.encode(List.of(new ChatMessage("system", "only instructions"))))).isEqualTo(JevReason.NO_CONTEXT);
        assertThat(skip(p.encode(List.of(new ChatMessage("tool", "result"))))).isEqualTo(JevReason.UNSUPPORTED_CONTEXT);
        assertThat(skip(p.encode(List.of(new ChatMessage(null, "x"))))).isEqualTo(JevReason.UNSUPPORTED_CONTEXT);
        assertThat(skip(p.encode(List.of(new ChatMessage("user", "look", List.of(ContentPart.image("https://x/y.png")))))))
                .isEqualTo(JevReason.UNSUPPORTED_CONTEXT);
        var tiny = new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(32, 4, 16384), 0.000001);
        assertThat(skip(tiny.encode(MESSAGES))).isEqualTo(JevReason.INPUT_LIMIT);
        var oneMessage = new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(1, 8000, 16384), 0.000001);
        assertThat(skip(oneMessage.encode(List.of(new ChatMessage("system", "a"), new ChatMessage("user", "b"))))).isEqualTo(JevReason.INPUT_LIMIT);
        var oneByte = new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(32, 8000, 1), 0.000001);
        assertThat(skip(oneByte.encode(MESSAGES))).isEqualTo(JevReason.INPUT_LIMIT);
        for (JevReason r : List.of(JevReason.NO_CONTEXT, JevReason.UNSUPPORTED_CONTEXT, JevReason.INPUT_LIMIT, JevReason.SERIALIZATION)) {
            assertThat(r.category()).isEqualTo(JevReason.Category.SKIPPED);
        }
    }

    @Test void oversizedInputIsSkippedNeverTruncated() throws Exception {
        // A conversation over the limit produces NO payload - there is no shorter payload to compare
        // against, which is the point: nothing is ever cut to fit.
        var p = new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(32, 10, 16384), 0.000001);
        var ok = p.encode(List.of(new ChatMessage("user", "0123456789")));
        assertThat(ok).isInstanceOf(JevProtocol.Payload.class);
        assertThat(p.encode(List.of(new ChatMessage("user", "0123456789A")))).isInstanceOf(JevProtocol.Skip.class);
    }

    @Test void aValidAnswerDecodesWithItsUsageAndIsNotPolicy() throws Exception {
        var decoded = protocol().decode(bytes(response("code", .2)));
        assertThat(decoded.valid()).isTrue();
        assertThat(decoded.answer().task()).isEqualTo("code");
        assertThat(decoded.answer().confidence()).isEqualTo(.2);   // low confidence is STILL a valid answer here
        assertThat(decoded.usage().inputTokens()).isEqualTo(25);
        assertThat(decoded.problem()).isNull();
        assertThat(protocol().decode(bytes(response("unknown", 1))).valid()).isTrue();
    }

    @Test void missingUsageIsItsOwnProblemAndCarriesNoTokens() throws Exception {
        var root = response("code", 1);
        root.remove("usage");
        var decoded = protocol().decode(bytes(root));
        assertThat(decoded.valid()).isFalse();
        assertThat(decoded.problem()).isEqualTo(JevReason.INVALID_USAGE);
        assertThat(decoded.usage()).isNull();
        var negative = response("code", 1);
        ((ObjectNode) negative.get("usage")).put("input_tokens", -1);
        assertThat(protocol().decode(bytes(negative)).problem()).isEqualTo(JevReason.INVALID_USAGE);
    }

    @Test void contractViolationsAreBadProtocolButTheirValidUsageIsStillCounted() throws Exception {
        var version = response("code", 1);
        version.put("model", "jev-latest");
        var distribution = response("code", 1);
        ((ObjectNode) distribution.at("/answers/task/probabilities")).put("chat", 1);
        var choice = response("code", 1);
        ((ObjectNode) choice.at("/answers/task")).put("choice", "invented");
        var extraQuestion = response("code", 1);
        ((ObjectNode) extraQuestion.get("answers")).putObject("other");
        var noConfidence = response("code", 1);
        ((ObjectNode) noConfidence.at("/answers/task")).remove("confidence");
        var wrongType = response("code", 1);
        ((ObjectNode) wrongType.at("/answers/task")).put("type", "score");
        for (var invalid : List.of(version, distribution, choice, extraQuestion, noConfidence, wrongType)) {
            var decoded = protocol().decode(bytes(invalid));
            assertThat(decoded.valid()).as(invalid.toString()).isFalse();
            assertThat(decoded.problem()).as(invalid.toString()).isEqualTo(JevReason.BAD_PROTOCOL);
            assertThat(decoded.usage()).as("tokens were spent even on a malformed answer").isNotNull();
        }
    }

    @Test void malformedJsonDuplicateKeysAndTrailingTokensAreBadProtocol() throws Exception {
        var p = protocol();
        assertThat(p.decode("not json".getBytes(StandardCharsets.UTF_8)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
        assertThat(p.decode(new byte[0]).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
        assertThat(p.decode("[]".getBytes(StandardCharsets.UTF_8)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
        String duplicate = JSON.writeValueAsString(response("code", 1)).replace("\"model\":", "\"model\":\"jev-1.13.0\",\"model\":");
        assertThat(p.decode(duplicate.getBytes(StandardCharsets.UTF_8)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
        String trailing = JSON.writeValueAsString(response("code", 1)) + " {}";
        assertThat(p.decode(trailing.getBytes(StandardCharsets.UTF_8)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
    }

    @Test void argmaxMustAgreeWithTheChoiceWithinTolerance() throws Exception {
        var disagree = response("code", 1);
        var probabilities = (ObjectNode) disagree.at("/answers/task/probabilities");
        probabilities.put("code", 0.4).put("chat", 0.6);
        assertThat(protocol().decode(bytes(disagree)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
        var loose = new JevProtocol(JSON, "jev-1.13.0", new JevProtocol.Limits(32, 8000, 16384), 0.009);
        var nearlyOne = response("code", 1);
        ((ObjectNode) nearlyOne.at("/answers/task/probabilities")).put("code", 0.995);
        assertThat(loose.decode(bytes(nearlyOne)).valid()).isTrue();
        assertThat(protocol().decode(bytes(nearlyOne)).problem()).isEqualTo(JevReason.BAD_PROTOCOL);
    }

    private static JevReason skip(JevProtocol.Encoded encoded) {
        assertThat(encoded).isInstanceOf(JevProtocol.Skip.class);
        return ((JevProtocol.Skip) encoded).reason();
    }
}
