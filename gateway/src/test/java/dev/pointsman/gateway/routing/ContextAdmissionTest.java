package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Context admission, as the September 2026 review's token-counting round found it.
 *
 * <p>Three defects, and they compound. The context filter counts message text only, while the
 * reservation counts text plus tool definitions, so admission and routing disagree about the same
 * request. Input and output are checked against separate ceilings and never against each other,
 * so a request that fits neither half of a shared window passes both halves. And the reserved
 * output is a number the gateway invented rather than one it sends, so nothing upstream holds the
 * caller to it.
 *
 * <p>These pin the first two. The estimator's ACCURACY is a separate change and these tests
 * deliberately do not depend on it: every assertion here is about consistency and arithmetic,
 * which is why they hold whatever counts the tokens.
 */
class ContextAdmissionTest {

    @Test
    void anInputOnlyCeilingStillAppliesWithoutAKnownWindow() {
        assertThat(ContextFit.violation(9000, 100, 4096, null, 8000,
                dev.pointsman.gateway.registry.ContextOverflow.REFUSE,
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE)).contains("accepts 8000");
        assertThat(ContextFit.violation(8000, 100, 4096, null, 8000,
                dev.pointsman.gateway.registry.ContextOverflow.REFUSE,
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE)).isNull();
    }

    @Test
    void anImplicitOutboundCapFitsTheSelectedModelsRoomAndOutputCeiling() {
        assertThat(ContextFit.outputCap(null, 4096, 900, 1000, 800)).isEqualTo(100);
        assertThat(ContextFit.outputCap(null, 4096, 100, 10000, 800)).isEqualTo(800);
        assertThat(ContextFit.outputCap(2000, 4096, 900, 1000, 800)).isEqualTo(2000);
    }

    private static final int WINDOW = 128_000;
    private static final int MAX_OUTPUT = 16_384;

    private final TokenEstimator estimator = new TokenEstimator(4096);

    private static CatalogProperties.ModelMetadata model(Integer context) {
        return new CatalogProperties.ModelMetadata(null, null, "economy", null,
                List.of("text"), context, List.of(), List.of());
    }

    private static ConstraintFilter filterWith(Map<String, CatalogProperties.ModelMetadata> models) {
        return new ConstraintFilter(TestRegistries.catalog(
                new RoutingProperties(List.of(), "openai", Map.of()),
                new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new CatalogProperties(models)));
    }

    /** A request of roughly {@code tokens} estimated input, with an explicit output cap. */
    private static ChatCompletionRequest request(int approxInputTokens, Integer maxTokens,
                                                 List<ToolDefinition> tools) {
        String text = "a".repeat(approxInputTokens * 4);
        return new ChatCompletionRequest("g", List.of(new ChatMessage("user", text)),
                maxTokens, null, false, null, tools, null, null);
    }

    /** A tool definition worth roughly 4,000 tokens under the chars/4 heuristic. */
    private static ToolDefinition bigTool() {
        return new ToolDefinition("function", new FunctionDefinition("search",
                "x".repeat(16_000), JsonNodeFactory.instance.objectNode()));
    }

    private static final RouteCandidate GPT = RouteCandidate.of("openai", "gpt-4o-mini");

    // ── defect 1: the two counts disagree about the same request ────────────────

    @Test
    @DisplayName("the context filter counts the tool definitions the reservation charges for")
    void oneRequestMustNotHaveTwoTokenCounts() {
        // 1,000 tokens of text and a tool schema worth about 4,000 more, against a 5,000 window.
        // Counting text alone the request fits with room to spare; counting what the caller
        // actually sends, it does not. RequestProfile still answers the smaller number and is
        // meant to: it is the cheap routing feature. What must not happen is the ADMISSION
        // decision resting on it while the reservation charges for something else.
        ChatCompletionRequest withTools = request(1_000, 500, List.of(bigTool()));
        ConstraintFilter filter = filterWith(Map.of("gpt-4o-mini", model(5_000)));

        assertThat(RequestProfile.of(withTools).estimatedTokens())
                .as("the routing heuristic still sees text only, deliberately")
                .isLessThan(2_000);
        assertThat(estimator.account(withTools).promptTokens())
                .as("the accounting result sees the tools too")
                .isGreaterThan(4_000);

        assertThatThrownBy(() -> filter.apply(List.of(GPT), new RouteContext(withTools, "g")))
                .as("admission must use the accounting result, not the routing heuristic")
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    @DisplayName("the accounting result says what it covers and how far it can be trusted")
    void theAccountDescribesItself() {
        var account = estimator.account(request(1_000, 500, List.of(bigTool())));
        assertThat(account.kind()).isEqualTo(dev.pointsman.gateway.ratelimit.TokenAccount.Kind.ESTIMATE);
        assertThat(account.covered()).containsExactlyInAnyOrder(
                dev.pointsman.gateway.ratelimit.TokenAccount.Component.TEXT,
                dev.pointsman.gateway.ratelimit.TokenAccount.Component.TOOLS);
        assertThat(account.covered())
                .as("framing and media are NOT counted, and the result must not imply they are")
                .doesNotContain(dev.pointsman.gateway.ratelimit.TokenAccount.Component.FRAMING,
                        dev.pointsman.gateway.ratelimit.TokenAccount.Component.MEDIA);
        assertThat(account.proves())
                .as("an estimate cannot satisfy a mode that must not admit on an assumption")
                .isFalse();
        assertThat(account.total()).isEqualTo(account.promptTokens() + account.reservedOutput());
    }

    // ── defect 2: input and output are never checked against each other ─────────

    @Test
    @DisplayName("input plus the reserved output must fit a SHARED window, not each half separately")
    void aRequestThatFitsNeitherHalfMustNotPassBothHalves() {
        // 120k input and a 16k cap. Input alone fits the 128k window. The cap alone fits the
        // 16,384 output ceiling. Together they are 136k and the provider refuses.
        ChatCompletionRequest request = request(120_000, MAX_OUTPUT, null);
        ConstraintFilter filter = filterWith(Map.of("gpt-4o-mini", model(WINDOW)));

        assertThatThrownBy(() -> filter.apply(List.of(GPT), new RouteContext(request, "g")))
                .as("120,000 input + 16,384 reserved output = 136,384 against a 128,000 window")
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    @DisplayName("a cap the caller CHOSE is required in full and is never quietly shrunk")
    void anExplicitCapIsAContract() {
        // 120,000 + 16,384 does not fit 128,000, and the answer is to refuse rather than to
        // silently hand the provider a smaller cap than the caller asked for.
        ChatCompletionRequest explicit = request(120_000, MAX_OUTPUT, null);
        assertThat(estimator.account(explicit).outputExplicit()).isTrue();
        assertThat(estimator.account(explicit).requiredOutput(WINDOW, MAX_OUTPUT))
                .as("the caller's number, untouched")
                .isEqualTo(MAX_OUTPUT);
        assertThatThrownBy(() -> filterWith(Map.of("gpt-4o-mini", model(WINDOW)))
                .apply(List.of(GPT), new RouteContext(explicit, "g")))
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    @DisplayName("a cap the GATEWAY assumed is bounded by what the model could actually produce")
    void anAssumedCapIsBoundedByTheModel() {
        // The defect this exposes: the default reservation is a flat 4,096 whatever the model is,
        // so a 100-token request against a 1,000-token window read as 4,196 and was refused.
        ChatCompletionRequest small = request(100, null, null);
        var account = estimator.account(small);
        assertThat(account.outputExplicit()).isFalse();
        assertThat(account.reservedOutput()).as("the flat default, before any model is known").isEqualTo(4096);
        assertThat(account.requiredOutput(1_000, null))
                .as("against a 1,000-token window there are 900 tokens of room, not 4,096")
                .isEqualTo(900);
        assertThat(filterWith(Map.of("gpt-4o-mini", model(1_000)))
                .apply(List.of(GPT), new RouteContext(small, "g")))
                .as("a short request must not be refused by a reservation larger than the model")
                .containsExactly(GPT);

        // and when there is genuinely no room left, it is refused
        ChatCompletionRequest full = request(1_000, null, null);
        assertThatThrownBy(() -> filterWith(Map.of("gpt-4o-mini", model(1_000)))
                .apply(List.of(GPT), new RouteContext(full, "g")))
                .as("input fills the window, so there is nowhere for an answer to go")
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    @DisplayName("a request that genuinely fits, including its reserved output, still passes")
    void headroomIsNotRefused() {
        ChatCompletionRequest request = request(50_000, 8_000, null);
        ConstraintFilter filter = filterWith(Map.of("gpt-4o-mini", model(WINDOW)));

        assertThat(filter.apply(List.of(GPT), new RouteContext(request, "g")))
                .as("58,000 of a 128,000 window is not close to the boundary")
                .containsExactly(GPT);
    }

    @Test
    @DisplayName("an uncatalogued window is unknown, and unknown is not a refusal")
    void anUnknownWindowStillPasses() {
        ChatCompletionRequest request = request(120_000, MAX_OUTPUT, null);
        ConstraintFilter filter = filterWith(Map.of("gpt-4o-mini", model(null)));

        assertThat(filter.apply(List.of(GPT), new RouteContext(request, "g")))
                .as("refusing on a limit nobody declared would be inventing one")
                .containsExactly(GPT);
    }

    // ── the policy, and the fact that makes the two values differ ───────────────

    private static CatalogProperties.ModelMetadata truncatingModel(int window) {
        return new CatalogProperties.ModelMetadata(null, null, "economy", null, List.of("text"),
                window, List.of(), List.of(), null,
                dev.pointsman.gateway.registry.ContextOverflow.TRUNCATE);
    }

    private static ConstraintFilter filterWith(Map<String, CatalogProperties.ModelMetadata> models,
                                               ContextAdmissionPolicy policy) {
        return new ConstraintFilter(TestRegistries.catalog(
                new RoutingProperties(List.of(), "openai", Map.of()),
                new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new CatalogProperties(models)),
                new TokenEstimator(4096), policy);
    }

    @Test
    @DisplayName("provider-compatible admits an over-ask on a model whose provider truncates")
    void providerCompatibleFollowsTheProvider() {
        ChatCompletionRequest overAsk = request(120_000, MAX_OUTPUT, null);
        assertThat(filterWith(Map.of("gpt-4o-mini", truncatingModel(WINDOW)),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE)
                .apply(List.of(GPT), new RouteContext(overAsk, "g")))
                .as("Claude 4.5 and later accept this and stop generating at the window; refusing "
                        + "it here would be the gateway inventing a limit its provider does not have")
                .containsExactly(GPT);
    }

    @Test
    @DisplayName("reserve-output refuses the same request, because it wants the room guaranteed")
    void reserveOutputWantsTheRoomGuaranteed() {
        ChatCompletionRequest overAsk = request(120_000, MAX_OUTPUT, null);
        assertThatThrownBy(() -> filterWith(Map.of("gpt-4o-mini", truncatingModel(WINDOW)),
                ContextAdmissionPolicy.RESERVE_OUTPUT)
                .apply(List.of(GPT), new RouteContext(overAsk, "g")))
                .as("the stricter reading: a reply that stops mid-sentence is not what was asked for")
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    @DisplayName("truncation is a declared property of the row, never inferred from the adapter")
    void anUndeclaredRowIsRefusedUnderBothPolicies() {
        ChatCompletionRequest overAsk = request(120_000, MAX_OUTPUT, null);
        for (ContextAdmissionPolicy policy : ContextAdmissionPolicy.values()) {
            assertThatThrownBy(() -> filterWith(Map.of("gpt-4o-mini", model(WINDOW)), policy)
                    .apply(List.of(GPT), new RouteContext(overAsk, "g")))
                    .as("%s: a row that has not said its provider truncates has not promised it", policy)
                    .isInstanceOf(ContextWindowExceededException.class);
        }
    }

    @Test
    @DisplayName("the policy property defaults to provider-compatible and refuses a value it cannot read")
    void thePolicyIsParsedStrictly() {
        assertThat(dev.pointsman.gateway.config.ContextAdmissionConfig.parse(null)).isEqualTo(ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(dev.pointsman.gateway.config.ContextAdmissionConfig.parse("  ")).isEqualTo(ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(dev.pointsman.gateway.config.ContextAdmissionConfig.parse("reserve-output")).isEqualTo(ContextAdmissionPolicy.RESERVE_OUTPUT);
        assertThat(dev.pointsman.gateway.config.ContextAdmissionConfig.parse("RESERVE_OUTPUT")).isEqualTo(ContextAdmissionPolicy.RESERVE_OUTPUT);
        assertThatThrownBy(() -> dev.pointsman.gateway.config.ContextAdmissionConfig.parse("strict"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("provider-compatible")
                .hasMessageContaining("strict");
    }

    @Test
    @DisplayName("a declared input ceiling below the window is checked on its own")
    void aSeparateInputCeilingIsHonoured() {
        // GPT-5.6 Sol's shape: 922,000 of input inside a 1,050,000 window.
        var withCeiling = new CatalogProperties.ModelMetadata(null, null, "economy", null,
                List.of("text"), 1_050_000, List.of(), List.of(), 922_000, null);
        ChatCompletionRequest overInput = request(950_000, 1_000, null);

        assertThatThrownBy(() -> filterWith(Map.of("gpt-4o-mini", withCeiling),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE)
                .apply(List.of(GPT), new RouteContext(overInput, "g")))
                .as("950,000 input fits the 1,050,000 window and exceeds the 922,000 input ceiling")
                .isInstanceOf(ContextWindowExceededException.class);

        assertThat(filterWith(Map.of("gpt-4o-mini", withCeiling),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE)
                .apply(List.of(GPT), new RouteContext(request(900_000, 1_000, null), "g")))
                .as("900,000 is inside both")
                .containsExactly(GPT);
    }

    // ── the OTHER gate: the one every fallback hop goes through ─────────────────

    private static PipelineContext pipeline(Integer window, Integer maxInput,
                                            dev.pointsman.gateway.registry.ContextOverflow overflow,
                                            Requirements requirements,
                                            ContextAdmissionPolicy policy) {
        var entry = new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry(
                "openai", "gpt-4o-mini", null, null, window, MAX_OUTPUT, Map.of(), null, null,
                List.of(), dev.pointsman.gateway.registry.Lifecycle.ACTIVE, null, null, null,
                null, null, null, maxInput, overflow);
        var snapshot = new dev.pointsman.gateway.registry.RegistrySnapshot(
                1L, Map.of("gpt-4o-mini", entry), Map.of(), Map.of(), Map.of());
        var allowSet = new dev.pointsman.gateway.identity.EffectiveAllowSet(
                Map.of("gpt-4o-mini", new dev.pointsman.gateway.identity.EffectiveAllowSet.AllowedModel(
                        "gpt-4o-mini", Set.of(), dev.pointsman.gateway.registry.Lifecycle.ACTIVE)),
                Set.of(), Map.of(), false);
        return new PipelineContext(snapshot, allowSet, requirements, null, policy, 4096);
    }

    private static Requirements sized(long contextFloor, Integer outputFloor) {
        return new Requirements(Set.of(), false, false, false, contextFloor, outputFloor);
    }

    @Test
    @DisplayName("the gate the FALLBACK LADDER uses applies the same rule, or a hop escapes the check")
    void everyHopIsJudgedTheSameWayAsTheFirstChoice() {
        // The filter sized this request against whatever the primary was. The ladder reaches
        // dispatch through PipelineContext and never through the filter chain, so a hop onto a
        // smaller model is the last place the arithmetic can be applied.
        var overAsk = pipeline(WINDOW, null, null, sized(120_000, MAX_OUTPUT),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(overAsk.violation("gpt-4o-mini"))
                .as("120,000 + 16,384 against a 128,000 window, on the hop path")
                .contains("shared window");
        assertThat(overAsk.eligible("gpt-4o-mini")).isFalse();

        var fits = pipeline(WINDOW, null, null, sized(50_000, 8_000),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(fits.eligible("gpt-4o-mini")).as("58,000 of 128,000 hops fine").isTrue();
    }

    @Test
    @DisplayName("the hop path honours the declared input ceiling and the truncate escape hatch too")
    void theHopPathHonoursBothNewFacts() {
        var overCeiling = pipeline(1_050_000, 922_000, null, sized(950_000, 1_000),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(overCeiling.violation("gpt-4o-mini"))
                .as("the separate input ceiling applies on a hop as well")
                .contains("922000");

        var truncating = pipeline(WINDOW, null,
                dev.pointsman.gateway.registry.ContextOverflow.TRUNCATE, sized(120_000, MAX_OUTPUT),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE);
        assertThat(truncating.eligible("gpt-4o-mini"))
                .as("a hop onto a model whose provider truncates is admitted, same as the filter")
                .isTrue();
        assertThat(pipeline(WINDOW, null,
                dev.pointsman.gateway.registry.ContextOverflow.TRUNCATE, sized(120_000, MAX_OUTPUT),
                ContextAdmissionPolicy.RESERVE_OUTPUT).eligible("gpt-4o-mini"))
                .as("and refused under the strict policy, on this gate too")
                .isFalse();
    }
}
