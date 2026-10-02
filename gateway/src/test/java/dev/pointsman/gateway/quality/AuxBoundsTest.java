package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.quality.auxiliary.AuxBounds;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review 07, R2: the auxiliary cost bound is an UPPER bound of the request as sent. Every expectation is hand-computed
 * from the rule (UTF-8 bytes + 16 per message + 32, plus cap x n, at the row's per-1k prices, rounded up).
 */
class AuxBoundsTest {

    static RegistrySnapshot.ModelEntry row(String in, String out, Integer maxOutput) {
        return new RegistrySnapshot.ModelEntry("p", "m", in == null ? null : new BigDecimal(in),
                out == null ? null : new BigDecimal(out), 100_000, maxOutput, Map.of(), null, null, List.of());
    }

    static ChatCompletionRequest req(String text, Integer cap) {
        return new ChatCompletionRequest("m", List.of(new ChatMessage("user", text)), cap, null, false);
    }

    @Test
    void theBoundIsBytesPlusFramingPlusTheCapAtTheRowsPrices() {
        // prompt 32 + 16 + 4 ("abcd") = 52; completion 100; in 0.01/1k, out 0.03/1k -> 0.00052 + 0.003 = 3520 micro-USD
        assertThat(AuxBounds.upperBoundMicros(row("0.01", "0.03", null), req("abcd", 100))).isEqualTo(3520L);
    }

    @Test
    void multiByteTextCountsItsBytesNotItsCharacters() {
        // "é" is 2 bytes: prompt 32 + 16 + 2 = 50 at 1.0/1k = 0.05 USD, no completion cost
        assertThat(AuxBounds.upperBoundMicros(row("1.0", "0", null), req("é", 1))).isEqualTo(50_000L);
    }

    @Test
    void nChoicesMultiplyTheCompletionBound() {
        ChatCompletionRequest three = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "a")), 10, null, false,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, 3, null, null, null, null);
        // prompt 49 at 0 + 10 x 3 tokens at 1.0/1k = 0.03 USD
        assertThat(AuxBounds.upperBoundMicros(row("0", "1.0", null), three)).isEqualTo(30_000L);
    }

    @Test
    void whatItCannotPriceIsUnboundedNotZero() {
        assertThat(AuxBounds.upperBoundMicros(row(null, "0.03", null), req("a", 10))).isNull();          // unpriced
        assertThat(AuxBounds.upperBoundMicros(row("0.01", "0.03", null), req("a", null))).isNull();      // no cap
        ChatMessage image = new ChatMessage("user", "look", List.of(new ContentPart("image_url", null,
                new ContentPart.ImageUrl("https://x/y.png", null))), null, null, null, null);
        assertThat(AuxBounds.upperBoundMicros(row("0.01", "0.03", null),
                new ChatCompletionRequest("m", List.of(image), 10, null, false))).isNull();             // image
        ChatCompletionRequest audio = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "a")), 10, null, false,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                JsonNodeFactory.instance.objectNode(), null, null, null);
        assertThat(AuxBounds.upperBoundMicros(row("0.01", "0.03", null), audio)).isNull();               // audio
    }

    @Test
    void theEnforcedCapIsTheCallersElseTheRowsAndIsWrittenOntoTheRequest() {
        assertThat(AuxBounds.withEnforcedCap(req("a", 50), row("0", "0", 64)).maxTokens()).isEqualTo(50);
        assertThat(AuxBounds.withEnforcedCap(req("a", null), row("0", "0", 64)).maxTokens()).isEqualTo(64);
        assertThat(AuxBounds.withEnforcedCap(req("a", null), row("0", "0", null))).isNull();
    }

    @Test
    void bothCapSpellingsAreSetToTheTighterOne() {
        ChatCompletionRequest both = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "a")), 80, null, false,
                null, null, null, null, 40, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        ChatCompletionRequest out = AuxBounds.withEnforcedCap(both, row("0", "0", 64));
        assertThat(out.maxTokens()).isEqualTo(40);
        assertThat(out.maxCompletionTokens()).isEqualTo(40);
    }
}
