package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.auxiliary.AuxBounds;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The auxiliary cost contract (review 07 R2, narrowed by review 10 C5). Supported forms: every billed field moves the
 * bound. Everything outside the contract is REFUSED with its reason, never bounded on a guess. Expectations are
 * hand-computed from the stated rule (UTF-8 bytes of role, content and name + 16 per message + 32, plus cap x n, at the
 * row's per-1k prices, rounded up) - an estimate under the byte-level tokenizer assumption, not a universal limit.
 */
class AuxBoundsTest {

    static final Set<String> ADAPTERS = AuxBounds.DEFAULT_ADAPTERS;
    static final JsonNodeFactory N = JsonNodeFactory.instance;

    static RegistrySnapshot.ModelEntry row(String in, String out, Integer maxOutput) {
        return new RegistrySnapshot.ModelEntry("p", "m", in == null ? null : new BigDecimal(in),
                out == null ? null : new BigDecimal(out), 100_000, maxOutput, Map.of(), null, null, List.of());
    }

    /** Canonical constructor: every request field explicit (the 24 components, in order). */
    static ChatCompletionRequest req(List<ChatMessage> messages, Integer maxTokens, Boolean stream, String tier,
                                     List<ToolDefinition> tools, Object toolChoice, Integer maxCompletion,
                                     Object responseFormat, Integer n, Object audio, Object modalities, Object prediction,
                                     Object webSearch) {
        return new ChatCompletionRequest("m", messages, maxTokens, null, stream, tier, tools,
                (com.fasterxml.jackson.databind.JsonNode) toolChoice, null, maxCompletion, null, null, null, null, null, null,
                null, null, (com.fasterxml.jackson.databind.JsonNode) responseFormat, n,
                (com.fasterxml.jackson.databind.JsonNode) audio, (com.fasterxml.jackson.databind.JsonNode) modalities,
                (com.fasterxml.jackson.databind.JsonNode) prediction, (com.fasterxml.jackson.databind.JsonNode) webSearch);
    }

    static ChatCompletionRequest text(String content, Integer cap) {
        return new ChatCompletionRequest("m", List.of(new ChatMessage("user", content)), cap, null, false);
    }

    static AuxBounds.Quoting quote(ChatCompletionRequest r) {
        return AuxBounds.quote("openai", ADAPTERS, row("0.01", "0.03", null), r);
    }

    static long bound(ChatCompletionRequest r) {
        AuxBounds.Quoting q = quote(r);
        assertThat(q.unsupported()).as("expected a supported form").isNull();
        return q.quote().boundMicros();
    }

    // ── supported forms: the bound and every billed field ─────────────────────────────────────────────────────────

    @Test
    void theBoundIsBytesPlusFramingPlusTheCapAtTheRowsPrices() {
        // prompt 32 + 16 + 4 ("user") + 4 ("abcd") = 56; completion 100; in 0.01/1k, out 0.03/1k -> 0.00056 + 0.003
        assertThat(bound(text("abcd", 100))).isEqualTo(3560L);
    }

    @Test
    void everyBilledFieldOfTheSupportedFormMovesTheBound() {
        long base = bound(text("abcd", 100));
        assertThat(bound(text("abcde", 100))).isGreaterThan(base);                                  // content
        assertThat(bound(text("abcd", 101))).isGreaterThan(base);                                   // output cap
        ChatMessage named = new ChatMessage("user", "abcd", List.of(), null, null, null, "alice");
        assertThat(bound(new ChatCompletionRequest("m", List.of(named), 100, null, false))).isGreaterThan(base);   // name
        ChatMessage system = new ChatMessage("system", "abcd");
        assertThat(bound(new ChatCompletionRequest("m", List.of(system), 100, null, false))).isGreaterThan(base); // role bytes
        assertThat(bound(req(List.of(new ChatMessage("user", "abcd")), 100, false, null, null, null, null, null, 3, null,
                null, null, null))).isGreaterThan(base);                                            // n choices
        assertThat(bound(new ChatCompletionRequest("m", List.of(new ChatMessage("user", "abcd"),
                new ChatMessage("assistant", "x")), 100, null, false))).isGreaterThan(base);         // history
    }

    @Test
    void multiByteTextCountsItsBytesNotItsCharacters() {
        // prompt 32 + 16 + 4 ("user") + 2 ("é" is 2 bytes) = 54 at 1.0/1k = 0.054 USD, no completion cost
        assertThat(AuxBounds.quote("openai", ADAPTERS, row("1.0", "0", null), text("é", 1)).quote().boundMicros())
                .isEqualTo(54_000L);
    }

    @Test
    void autoAndDefaultServiceTiersAreSupported() {
        assertThat(quote(req(List.of(new ChatMessage("user", "a")), 10, false, "auto", null, null, null, null, null, null,
                null, null, null)).unsupported()).isNull();
        assertThat(quote(req(List.of(new ChatMessage("user", "a")), 10, false, "default", null, null, null, null, null,
                null, null, null, null)).unsupported()).isNull();
    }

    // ── outside the contract: refused before sending, with the reason ─────────────────────────────────────────────

    static String refusal(ChatCompletionRequest r) {
        AuxBounds.Quoting q = quote(r);
        assertThat(q.quote()).as("must be refused, not bounded").isNull();
        return q.unsupported();
    }

    @Test
    void toolHistoryAndToolDeclarationsAreRefused() {
        ChatMessage result = new ChatMessage("tool", "42", List.of(), null, null, "call-123", null);
        assertThat(refusal(new ChatCompletionRequest("m", List.of(new ChatMessage("user", "q"), result), 10, null, false)))
                .contains("role tool");
        ChatMessage resultAsAssistant = new ChatMessage("assistant", "42", List.of(), null, null, "call-123", null);
        assertThat(refusal(new ChatCompletionRequest("m", List.of(resultAsAssistant), 10, null, false)))
                .isEqualTo("tool-result history");
        ChatMessage calls = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("c1", "function", new FunctionCall("f", "{}"))), null, null);
        assertThat(refusal(new ChatCompletionRequest("m", List.of(calls), 10, null, false))).isEqualTo("tool-call history");
        assertThat(refusal(req(List.of(new ChatMessage("user", "a")), 10, false, null,
                List.of(new ToolDefinition("function", new FunctionDefinition("f", "d", null, null))), null, null, null, null,
                null, null, null, null))).isEqualTo("tool definitions");
        assertThat(refusal(req(List.of(new ChatMessage("user", "a")), 10, false, null, null, N.textNode("auto"), null, null,
                null, null, null, null, null))).isEqualTo("tool_choice");
    }

    @Test
    void billingModesTheBoundDoesNotModelAreRefused() {
        List<ChatMessage> m = List.of(new ChatMessage("user", "a"));
        assertThat(refusal(req(m, 10, false, "priority", null, null, null, null, null, null, null, null, null)))
                .isEqualTo("service_tier priority");
        assertThat(refusal(req(m, 10, false, null, null, null, null, N.objectNode().put("type", "json_schema"), null, null,
                null, null, null))).isEqualTo("response_format");
        assertThat(refusal(req(m, 10, false, null, null, null, null, null, null, N.objectNode(), null, null, null)))
                .isEqualTo("audio or output modalities");
        assertThat(refusal(req(m, 10, false, null, null, null, null, null, null, null, N.arrayNode().add("audio"), null, null)))
                .isEqualTo("audio or output modalities");
        assertThat(refusal(req(m, 10, false, null, null, null, null, null, null, null, null, N.objectNode(), null)))
                .isEqualTo("predicted output");
        assertThat(refusal(req(m, 10, false, null, null, null, null, null, null, null, null, null, N.objectNode())))
                .isEqualTo("web search");
        assertThat(refusal(req(m, 10, true, null, null, null, null, null, null, null, null, null, null))).isEqualTo("streaming");
        ChatMessage image = new ChatMessage("user", "look", List.of(new ContentPart("image_url", null,
                new ContentPart.ImageUrl("https://x/y.png", null))), null, null, null, null);
        assertThat(refusal(new ChatCompletionRequest("m", List.of(image), 10, null, false))).isEqualTo("non-text content");
        assertThat(refusal(text("a", null))).isEqualTo("no output cap on the outbound request");
    }

    @Test
    void anUndeclaredAdapterAnUnpricedRowOrACacheWritePremiumIsRefused() {
        assertThat(AuxBounds.quote("anthropic", ADAPTERS, row("0.01", "0.03", null), text("a", 10)).unsupported())
                .contains("not declared bounded");
        assertThat(AuxBounds.quote(null, ADAPTERS, row("0.01", "0.03", null), text("a", 10)).unsupported())
                .contains("not declared bounded");
        assertThat(AuxBounds.quote("openai", ADAPTERS, row(null, "0.03", null), text("a", 10)).unsupported())
                .contains("not priced per token");
        RegistrySnapshot.ModelEntry premium = new RegistrySnapshot.ModelEntry("p", "m", new BigDecimal("0.01"),
                new BigDecimal("0.03"), 100_000, null, Map.of(), null, null, List.of(), null, null, null, null, null,
                null, new BigDecimal("0.0125"));
        assertThat(AuxBounds.quote("openai", ADAPTERS, premium, text("a", 10)).unsupported()).contains("cache-write");
    }

    // ── the pricing identity travels with the attempt ─────────────────────────────────────────────────────────────

    @Test
    void theQuoteCarriesItsPricingIdentityAndPricesObservedUsageWithIt() {
        AuxBounds.Quote q = quote(text("abcd", 100)).quote();
        assertThat(q.model()).isEqualTo("m");
        assertThat(q.inputPer1k()).isEqualByComparingTo("0.01");
        assertThat(q.outputPer1k()).isEqualByComparingTo("0.03");
        // 40 prompt + 20 completion at the CAPTURED rates: 0.0004 + 0.0006 = 1000 micro-USD
        assertThat(q.actualMicros(new Usage(40, 20, 60))).isEqualTo(1000L);
        assertThat(q.actualMicros(null)).isNull();                                                  // unobserved
    }

    @Test
    void theEnforcedCapIsTheTighterCallerCapElseTheRowsAndLandsOnBothSpellings() {
        assertThat(AuxBounds.withEnforcedCap(text("a", 50), row("0", "0", 64)).maxTokens()).isEqualTo(50);
        assertThat(AuxBounds.withEnforcedCap(text("a", null), row("0", "0", 64)).maxTokens()).isEqualTo(64);
        assertThat(AuxBounds.withEnforcedCap(text("a", null), row("0", "0", null))).isNull();
        ChatCompletionRequest both = req(List.of(new ChatMessage("user", "a")), 80, false, null, null, null, 40, null, null,
                null, null, null, null);
        ChatCompletionRequest out = AuxBounds.withEnforcedCap(both, row("0", "0", 64));
        assertThat(out.maxTokens()).isEqualTo(40);
        assertThat(out.maxCompletionTokens()).isEqualTo(40);
    }
}
