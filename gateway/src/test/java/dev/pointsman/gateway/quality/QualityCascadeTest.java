package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.exception.QualityCascadeRefusedException;
import dev.pointsman.gateway.exception.QualityCascadeUnsupportedException;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.quality.cascade.CascadeOutcome;
import dev.pointsman.gateway.quality.cascade.CascadeVerifier;
import dev.pointsman.gateway.quality.cascade.QualityCascade;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The bounded cascade's state machine (S7; AQ49, AQ50, AQ51, AQ52). Every refusal is asserted as a THROW (nothing
 * returned means nothing released), every escalation as exactly one reserve and exactly one settle on the operator
 * account, and the provider-call count bounds the stages: never more than one escalation call.
 */
class QualityCascadeTest {

    static final String GROUP = "qsupport";
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", rate("0.0001"), "base", rate("0.003"), "base2", rate("0.002"), "free", new PricingProperties.ModelRate(null, null))));
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final FakeLedger ledger = new FakeLedger();
    final AtomicInteger escalationCalls = new AtomicInteger();
    final AtomicBoolean breakerOpen = new AtomicBoolean();
    /** The router's destination test as the cascade sees it; the default is the real Gate-2 predicate. */
    QualityCascade.DestinationGate gate = (pl, c) -> breakerOpen.get() ? "unhealthy: breaker open" : pl.violation(c.model());
    /** The admission context the request was pinned under (all models allowed, nothing required). */
    dev.pointsman.gateway.routing.PipelineContext pipeline = pipeline(registry.snapshot(),
            dev.pointsman.gateway.routing.Requirements.none());
    final List<ChatCompletionRequest> sent = new ArrayList<>();
    /** The LIVE registry the cascade reads at dispatch (admission's pinned copy is {@link #pipeline}'s). */
    java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> live = registry::snapshot;

    /** A snapshot whose rows declare windows and maximum outputs (the pricing fixture declares neither). */
    static dev.pointsman.gateway.registry.RegistrySnapshot sized(String provider, int baseWindow, Integer baseMaxOutput) {
        Map<String, dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry> models = new java.util.HashMap<>();
        models.put("cheap", new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry(provider, "cheap",
                new BigDecimal("0.0001"), new BigDecimal("0.0001"), 100_000, 4096, Map.of(), null, null, List.of()));
        models.put("base", new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry(provider, "base",
                new BigDecimal("0.003"), new BigDecimal("0.003"), baseWindow, baseMaxOutput, Map.of(), null, null, List.of()));
        return new dev.pointsman.gateway.registry.RegistrySnapshot(1, models, Map.of(), Map.of(), Map.of());
    }

    static dev.pointsman.gateway.routing.PipelineContext pipeline(dev.pointsman.gateway.registry.RegistrySnapshot snapshot,
                                                                  dev.pointsman.gateway.routing.Requirements requirements) {
        var allowSet = new dev.pointsman.gateway.identity.EffectiveAllowSetCalculator(true).compute(
                dev.pointsman.gateway.identity.IdentityBundle.allInherit(null, true,
                        dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE), snapshot);
        return new dev.pointsman.gateway.routing.PipelineContext(snapshot, allowSet, requirements, null);
    }
    Function<ChatCompletionRequest, ChatCompletionResponse> escalationAnswer = r -> answer("base", "{\"total\": 3}")
            .withUsage(new dev.pointsman.gateway.api.dto.Usage(10, 5, 15));   // priced at the CAPTURED $0.003/1k: 45

    static PricingProperties.ModelRate rate(String r) {
        return new PricingProperties.ModelRate(new BigDecimal(r), new BigDecimal(r));
    }

    static QualityProperties props(String verifier, long maxStageMicros, int timeoutMs) {
        return new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null,
                new QualityProperties.Aux(true, "ops", 10, 1_000_000, 1_000_000, 4, 1_000_000, 0, 60_000, null), null, null,
                new QualityProperties.Cascade(true, 1, maxStageMicros, List.of(GROUP), verifier, timeoutMs));
    }

    QualityCascade cascade(String verifier) {
        return cascade(props(verifier, 1_000_000, 1_000));
    }

    QualityCascade cascade(QualityProperties p) {
        LlmProvider provider = new LlmProvider() {
            public String name() { return "v"; }
            public boolean supports(String model) { return true; }
            public ChatCompletionResponse complete(ChatCompletionRequest request) {
                escalationCalls.incrementAndGet();
                sent.add(request);
                return escalationAnswer.apply(request);
            }
            public Flux<dev.pointsman.gateway.api.dto.ChatChunk> stream(ChatCompletionRequest request) { return Flux.empty(); }
        };
        String providerName = registry.snapshot().entry("base").provider();
        QualityCascade c = new QualityCascade(p, ledger, name -> name.equals(providerName) ? Optional.of(provider) : Optional.empty(),
                () -> live.get(), (pl, cand) -> gate.violation(pl, cand), Executors.newVirtualThreadPerTaskExecutor(), meters);
        c.setDispatch(dev.pointsman.gateway.quality.auxiliary.AuxDispatch.of(new dev.pointsman.gateway.routing.SingleAttemptDispatch(dev.pointsman.gateway.routing.ProviderCredentialPool.deploymentOnly(), io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(), null)));   // the real governed seam (C4)
        return c;
    }

    static ChatCompletionResponse answer(String model, String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), null);
    }

    static ChatCompletionResponse toolCall(String model) {
        ChatMessage m = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("c1", "function", new FunctionCall("f", "{}"))), null, null);
        return new ChatCompletionResponse("id", "chat.completion", 1L, model, List.of(new ChatChoice(0, m, "tool_calls")), null);
    }

    static QualityRouteConstraint constraint(String... qualified) {
        return new QualityRouteConstraint("dec-1", GROUP, "qs", "pd", "pl", 1L, Set.of(qualified), Map.of(),
                List.of("base"), null, null, 0.0, UUID.randomUUID(), "fields", "3", "group_default");
    }

    static ChatCompletionRequest request(Integer maxTokens) {
        return new ChatCompletionRequest(GROUP, List.of(new ChatMessage("user", "extract the total")), maxTokens, null, false);
    }

    final List<ChatCompletionResponse> guarded = new ArrayList<>();
    final UnaryOperator<ChatCompletionResponse> guard = r -> {
        guarded.add(r);
        return r;
    };

    QualityCascade.Released run(QualityCascade c, ChatCompletionResponse primary, QualityRouteConstraint q) {
        return c.run(GROUP, pipeline, request(50), q, primary, guard);
    }

    static void refusedWith(Runnable r, CascadeOutcome outcome) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(QualityCascadeRefusedException.class, e -> {
            assertThat(e.reason()).isEqualTo(outcome.token());
            assertThat(e.getHttpStatus()).isEqualTo(502);
            assertThat(e.getCode()).isEqualTo("quality_cascade_unverified");
        });
    }

    // ── AQ49: verifier accepts, rejects, abstains, fails; the final model can be wrong too ─────────────────────

    @Test
    void aq49_anAcceptedPrimaryIsReleasedWithoutEscalationOrAuxiliarySpend() {
        var released = run(cascade("json-fields:total"), answer("cheap", "{\"total\": 3}"), constraint("cheap"));
        assertThat(released.outcome()).isEqualTo(CascadeOutcome.PRIMARY_ACCEPTED);
        assertThat(released.servedModel()).isEqualTo("cheap");
        assertThat(released.header()).isEqualTo("primary_accepted; stages=1; check=format");
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void aq49_aRejectedPrimaryEscalatesOnceAndTheAcceptedEscalationIsReleasedAfterOutputGuardrails() {
        var released = run(cascade("json-fields:total"), answer("cheap", "the total is 3"), constraint("cheap"));
        assertThat(released.outcome()).isEqualTo(CascadeOutcome.ESCALATED_ACCEPTED);
        assertThat(released.servedModel()).isEqualTo("base");
        assertThat(released.header()).isEqualTo("escalated_accepted; stages=2; check=format");
        assertThat(escalationCalls.get()).isEqualTo(1);
        assertThat(guarded).hasSize(1);                                         // the escalated answer was guarded
        assertThat(ledger.reserved).containsExactly("CASCADE:dec-1");           // correlated by the decision id
        assertThat(ledger.settled).hasSize(1).first().satisfies(s -> {
            assertThat(s.attempt()).isEqualTo(released.escalationAttempt());    // the release names its stage
            assertThat(s.micros()).isEqualTo(45L);                              // (10 + 5) x $0.003 / 1k, admitted rates
        });
    }

    @Test
    void aq49_anAbstainingPrimaryIsNotReleasedEither() {
        var released = run(cascade("json-object"), toolCall("cheap"), constraint("cheap"));
        assertThat(released.outcome()).isEqualTo(CascadeOutcome.ESCALATED_ACCEPTED);
        assertThat(escalationCalls.get()).isEqualTo(1);
    }

    @Test
    void aq49_aVerifierThatThrowsReleasesNothingAndDoesNotEscalate() {
        QualityCascade c = cascade("json-object");
        List<ChatChoice> exploding = new java.util.AbstractList<>() {
            @Override
            public ChatChoice get(int i) {
                throw new IllegalStateException("boom");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        ChatCompletionResponse hostile = new ChatCompletionResponse("id", "chat.completion", 1L, "cheap", exploding, null);
        refusedWith(() -> run(c, hostile, constraint("cheap")), CascadeOutcome.VERIFIER_FAILED);
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void aq49_theFinalModelIsNotAssumedCorrect_aRejectedEscalationIsRefusedButStillSettled() {
        escalationAnswer = r -> answer("base", "I think it is 3").withUsage(new dev.pointsman.gateway.api.dto.Usage(10, 5, 15));
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.FINAL_REJECTED);
        assertThat(escalationCalls.get()).isEqualTo(1);
        assertThat(ledger.settled).hasSize(1);                                  // spent work stays accounted
        assertThat(ledger.settled.get(0).micros()).isEqualTo(45L);
    }

    @Test
    void aq49_anAbstainingEscalationIsRefused() {
        escalationAnswer = r -> toolCall("base");
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.FINAL_ABSTAINED);
    }

    @Test
    void aq49_aRejectedBaselineHasNowhereToEscalate() {
        refusedWith(() -> run(cascade("json-object"), answer("base", "three"), constraint("cheap")),
                CascadeOutcome.NO_ESCALATION);
        // served by the SECOND baseline (the first had failed over): still a baseline, still nowhere to go
        QualityRouteConstraint twoBaselines = new QualityRouteConstraint("dec-1", GROUP, "qs", "pd", "pl", 1L,
                Set.of("cheap"), Map.of(), List.of("base", "base2"), null, null, 0.0, UUID.randomUUID(), "fields", "3",
                "group_default");
        refusedWith(() -> run(cascade("json-object"), answer("base2", "three"), twoBaselines),
                CascadeOutcome.NO_ESCALATION);
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint()),   // nothing qualified
                CascadeOutcome.NO_ESCALATION);
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    // ── AQ50: the escalation cannot be funded or bounded ───────────────────────────────────────────────────────

    @Test
    void aq50_anUnfundedEscalationReleasesNothingAndCallsNoProvider() {
        ledger.refuse = "max_calls";
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_UNFUNDED);
        assertThat(escalationCalls.get()).isZero();
    }

    @Test
    void aq50_anEscalationWhoseUpperBoundExceedsTheStageCeilingIsNotAttempted() {
        // the bound of the request AS SENT: prompt 32 + 16 + 4 ("user") + 17 ("extract the total") = 69 tokens, plus
        // its 50-token cap, at $0.003/1k each = 357 micro-USD; a ceiling of 356 refuses, 357 admits
        refusedWith(() -> run(cascade(props("json-object", 356, 1_000)), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_OVER_CEILING);
        assertThatCode(() -> run(cascade(props("json-object", 357, 1_000)), answer("cheap", "x"), constraint("cheap")))
                .doesNotThrowAnyException();                                     // the boundary itself is admitted
        assertThat(ledger.reserved).hasSize(1);
        assertThat(ledger.bounds).containsExactly(357L);                         // R2: exactly that bound is reserved
    }

    @Test
    void aq50_anEscalationWithNoOutputCapCannotBeBoundedAndIsNotAttempted() {
        QualityCascade c = cascade("json-object");
        refusedWith(() -> c.run(GROUP, pipeline, request(null), constraint("cheap"), answer("cheap", "x"), guard),
                CascadeOutcome.ESCALATION_UNBOUNDED);
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void aq50_anOpenBreakerOnTheBaselineMakesTheEscalationUnavailable() {
        breakerOpen.set(true);
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_UNAVAILABLE);
        assertThat(ledger.reserved).isEmpty();
    }

    // ── AQ51: streaming and tools are refused before any provider call ─────────────────────────────────────────

    @Test
    void aq51_aStreamOrAToolRequestToACascadeGroupIsRefusedAtTheDoor() {
        QualityCascade c = cascade("json-object");
        ChatCompletionRequest stream = new ChatCompletionRequest(GROUP, List.of(new ChatMessage("user", "x")), 50, null, true);
        assertThatThrownBy(() -> c.refuseUnsupported(stream)).isInstanceOfSatisfying(
                QualityCascadeUnsupportedException.class, e -> {
                    assertThat(e.getHttpStatus()).isEqualTo(400);
                    assertThat(e.getCode()).isEqualTo("quality_cascade_unsupported");
                });
        ChatCompletionRequest tools = new ChatCompletionRequest(GROUP, List.of(new ChatMessage("user", "x")), 50, null,
                false, null, List.of(new ToolDefinition("function", new FunctionDefinition("f", "d", null, null))), null, null);
        assertThatThrownBy(() -> c.refuseUnsupported(tools)).isInstanceOf(QualityCascadeUnsupportedException.class);
        // another group, and the same group without either, pass untouched
        assertThatCode(() -> c.refuseUnsupported(new ChatCompletionRequest("other", List.of(new ChatMessage("user", "x")),
                50, null, true))).doesNotThrowAnyException();
        assertThatCode(() -> c.refuseUnsupported(request(50))).doesNotThrowAnyException();
        assertThat(escalationCalls.get()).isZero();
    }

    // ── AQ52: cancellation, failure, duplicate settlement, bounded stages ──────────────────────────────────────

    @Test
    void aq52_aTimedOutEscalationIsSettledAsUnknownExposureOnceAndReleasesNothing() {
        escalationAnswer = r -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return answer("base", "{}");
        };
        refusedWith(() -> run(cascade(props("json-object", 1_000_000, 1_000)), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_FAILED);
        assertThat(ledger.settled).hasSize(1).first().satisfies(s -> {
            assertThat(s.micros()).isNull();
            assertThat(s.possiblySent()).isTrue();                              // may be billed: UNKNOWN, never zero
            assertThat(s.note()).isEqualTo("cascade_timeout");
        });
    }

    @Test
    void aq52_anEscalationProvenNeverSentIsReleasedNotCharged() {
        escalationAnswer = r -> {
            throw new RuntimeException(new ConnectException("refused"));
        };
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_FAILED);
        assertThat(ledger.settled).hasSize(1).first().satisfies(s -> {
            assertThat(s.micros()).isNull();
            assertThat(s.possiblySent()).isFalse();
        });
    }

    @Test
    void aq52_atMostOneEscalationCallWhateverTheVerdicts() {
        escalationAnswer = r -> answer("base", "still not json");
        QualityCascade c = cascade("json-object");
        for (int i = 0; i < 5; i++) {
            refusedWith(() -> run(c, answer("cheap", "x"), constraint("cheap")), CascadeOutcome.FINAL_REJECTED);
        }
        assertThat(escalationCalls.get()).isEqualTo(5);                         // one per request, never two
        assertThat(ledger.reserved).hasSize(5);
        assertThat(ledger.settled).hasSize(5);
        assertThat(ledger.settled.stream().map(FakeLedger.Settle::attempt).distinct()).hasSize(5);   // no double settle
        assertThat(meters.counter("pointsman.quality.cascade", "outcome", "final_rejected", "check", "format").count()).isEqualTo(5.0);
    }

    // ── review 07, R1: the escalation is a destination like any other ────────────────────────────────────────────

    @Test
    void r1_aDestinationThisCallerMayNotUseIsNeverCalledOrReserved() {
        gate = (pl, c) -> "is outside the effective allowed set A*";
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_NOT_ELIGIBLE);
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void r1_theRealGateRefusesABaselineMissingACapabilityTheRequestNeeds() {
        pipeline = pipeline(registry.snapshot(), new dev.pointsman.gateway.routing.Requirements(Set.of(), true, false, false, 0L, null));
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_NOT_ELIGIBLE);
        assertThat(escalationCalls.get()).isZero();
    }

    @Test
    void r1_theRealGateRefusesABaselineWhoseContextCannotHoldTheRequest() {
        var snap = sized(registry.snapshot().entry("base").provider(), 100, 64);
        live = () -> snap;
        pipeline = pipeline(snap, new dev.pointsman.gateway.routing.Requirements(Set.of(), false, false, false, 5_000L, null));
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_NOT_ELIGIBLE);
        assertThat(escalationCalls.get()).isZero();
    }

    @Test
    void r1_aRowRepointedBetweenAdmissionAndDispatchIsNotCalled() {
        String prov = registry.snapshot().entry("base").provider();
        pipeline = pipeline(sized(prov, 100_000, 64), dev.pointsman.gateway.routing.Requirements.none());  // pinned
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),       // live differs
                CascadeOutcome.ESCALATION_UNAVAILABLE);
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void r1_noAdmissionContextMeansNoEscalation() {
        gate = (pl, c) -> pl == null ? "has no admission context to be checked against" : null;
        pipeline = null;
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_NOT_ELIGIBLE);
        assertThat(escalationCalls.get()).isZero();
    }

    // ── review 07, R2: the reservation is the bound of the request AS SENT ───────────────────────────────────────

    @Test
    void r2_aCaplessRequestGoesOutWithTheRowsCapAndIsBoundedByIt() {
        var snap = sized(registry.snapshot().entry("base").provider(), 100_000, 64);
        live = () -> snap;
        pipeline = pipeline(snap, dev.pointsman.gateway.routing.Requirements.none());
        QualityCascade c = cascade("json-object");
        c.run(GROUP, pipeline, request(null), constraint("cheap"), answer("cheap", "x"), guard);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).maxTokens()).isEqualTo(64);                     // the cap is ON the outbound request
        assertThat(sent.get(0).model()).isEqualTo("base");
        // (32 + 16 + 4 + 17 bytes) + 64 tokens at $0.003/1k = 399 micro-USD - computed from what was sent
        assertThat(ledger.bounds).containsExactly(399L);
    }

    @Test
    void r2_anUnfundedOrUnboundedEscalationDispatchesNothing() {
        ledger.refuse = "spend_limit";
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "three"), constraint("cheap")),
                CascadeOutcome.ESCALATION_UNFUNDED);
        assertThat(escalationCalls.get()).isZero();
    }

    // ── review 10, C5: the supported contract and the attempt's pricing identity ────────────────────────────────

    @Test
    void c5_aRegistryRepriceBetweenAdmissionAndSettlementDoesNotChangeWhatIsSettled() {
        String prov = registry.snapshot().entry("base").provider();
        var repriced = dev.pointsman.gateway.registry.TestRegistries.ofPricing(new PricingProperties(Map.of(
                "cheap", rate("0.0001"), "base", rate("9.9")))).snapshot();
        escalationAnswer = r -> {
            live = () -> repriced;                                                 // the row is edited mid-attempt
            return answer("base", "{\"total\": 3}").withUsage(new dev.pointsman.gateway.api.dto.Usage(10, 5, 15));
        };
        run(cascade("json-object"), answer("cheap", "x"), constraint("cheap"));
        assertThat(prov).isNotNull();
        assertThat(ledger.settled.get(0).micros()).isEqualTo(45L);                 // the ADMITTED $0.003, not $9.9
    }

    @Test
    void c5_anUndeclaredAdapterTypeIsRefusedBeforeAnyCall() {
        String prov = registry.snapshot().entry("base").provider();
        var base = sized(prov, 100_000, 64);
        var withRow = new dev.pointsman.gateway.registry.RegistrySnapshot(2, base.models(), Map.of(), Map.of(), Map.of(prov,
                new dev.pointsman.gateway.registry.RegistrySnapshot.ProviderEntry(prov, "ollama", null, Map.of(), Map.of(),
                        null, true, null, true)));
        live = () -> withRow;
        pipeline = pipeline(withRow, dev.pointsman.gateway.routing.Requirements.none());
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_UNSUPPORTED);
        assertThat(escalationCalls.get()).isZero();
        assertThat(ledger.reserved).isEmpty();
    }

    @Test
    void d1_anAdmissionWhoseCommitIsUncertainIsNeverDispatched() {
        ledger.uncertain = true;
        refusedWith(() -> run(cascade("json-object"), answer("cheap", "x"), constraint("cheap")),
                CascadeOutcome.ESCALATION_UNFUNDED);
        assertThat(escalationCalls.get()).isZero();
    }

    // ── review 07, R7: a format check is a format check ─────────────────────────────────────────────────────────

    @Test
    void r7_aWellFormedWrongExtractionPassesTheFormatCheckAndIsDisclosedAsFormatOnly() {
        // the true total is 3; the answer says 999 - the right SHAPE, the wrong VALUE
        var released = run(cascade("json-fields:total"), answer("cheap", "{\"total\": 999}"), constraint("cheap"));
        assertThat(released.outcome()).isEqualTo(CascadeOutcome.PRIMARY_ACCEPTED);
        assertThat(released.header()).endsWith("check=format");
        assertThat(escalationCalls.get()).isZero();
    }

    @Test
    void r7_aWrongButAllowedLabelPassesTheFormatCheck() {
        var released = run(cascade("exact-choice:refund|exchange"), answer("cheap", "exchange"), constraint("cheap"));
        assertThat(released.outcome()).isEqualTo(CascadeOutcome.PRIMARY_ACCEPTED);
        assertThat(released.header()).contains("check=format");
    }

    @Test
    void r7_aTruncatedOrFilteredAnswerIsNotAcceptedEvenIfItParses() {
        for (String finish : List.of("length", "content_filter")) {
            ChatCompletionResponse cut = new ChatCompletionResponse("id", "chat.completion", 1L, "cheap",
                    List.of(new ChatChoice(0, new ChatMessage("assistant", "{\"total\": 3}"), finish)), null);
            assertThat(CascadeVerifier.parse("json-fields:total").verify(cut)).isEqualTo(CascadeVerifier.Verdict.ABSTAIN);
        }
    }

    @Test
    void r7_semanticVerificationIsNotImplementedAndSaysSo() {
        for (String spec : List.of("semantic:invoice-total@1", "judge:gpt-4o", "llm-judge")) {
            assertThatThrownBy(() -> CascadeVerifier.parse(spec)).hasMessageContaining("NOT IMPLEMENTED");
        }
    }

    // ── the verifiers and the configuration door ───────────────────────────────────────────────────────────────

    @Test
    void verifiersAreStrictAndDeterministic() {
        CascadeVerifier fields = CascadeVerifier.parse("json-fields:total,currency");
        assertThat(fields.verify(answer("m", "{\"total\": 3, \"currency\": \"EUR\"}"))).isEqualTo(CascadeVerifier.Verdict.ACCEPT);
        assertThat(fields.verify(answer("m", "{\"total\": 3}"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThat(fields.verify(answer("m", "{\"total\": 3, \"currency\": null}"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        CascadeVerifier object = CascadeVerifier.parse("json-object");
        assertThat(object.verify(answer("m", "```json\n{}\n```"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThat(object.verify(answer("m", "{} trailing"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThat(object.verify(answer("m", "{\"a\":1,\"a\":2}"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThat(object.verify(answer("m", "[1]"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThat(object.verify(answer("m", "{" + "\"k\":\"" + "x".repeat(CascadeVerifier.MAX_CHARS) + "\"}")))
                .isEqualTo(CascadeVerifier.Verdict.ABSTAIN);
        assertThat(object.verify(answer("m", null))).isEqualTo(CascadeVerifier.Verdict.ABSTAIN);
        CascadeVerifier choice = CascadeVerifier.parse("exact-choice:refund|exchange");
        assertThat(choice.verify(answer("m", " refund\n"))).isEqualTo(CascadeVerifier.Verdict.ACCEPT);
        assertThat(choice.verify(answer("m", "Refund"))).isEqualTo(CascadeVerifier.Verdict.REJECT);
        assertThatThrownBy(() -> CascadeVerifier.parse("regex:.*")).hasMessageContaining("not a deterministic verifier");
        assertThatThrownBy(() -> CascadeVerifier.parse("json-fields:")).hasMessageContaining("names no field");
    }

    @Test
    void enablingTheCascadeNamesEveryMissingPrerequisite() {
        QualityProperties.Aux aux = new QualityProperties.Aux(true, "ops", 10, 1_000_000, 1_000_000, 4, 1_000_000, 0, 60_000, null);
        QualityProperties.Aux noAux = new QualityProperties.Aux(false, null, 0, 0, 0, 0, 0, 0, 60_000, null);
        assertThatThrownBy(() -> new QualityProperties(false, 10_000, 168, 60, 256, 20_000, 262_144, null, aux, null, null,
                new QualityProperties.Cascade(true, 1, 1000, List.of(GROUP), "json-object", 30_000)))
                .hasMessageContaining("requires pointsman.quality.enabled");
        assertThatThrownBy(() -> new QualityProperties.Aux(true, "ops", 10, 1_000_000, 1_000_000, 4, 1_000, 1_000, 60_000, null))
                .hasMessageContaining("reservation-micros is retired");
        assertThatThrownBy(() -> new QualityProperties.Aux(true, "ops", 10, 1_000, 1_000, 4, 5_000, 0, 60_000, null))
                .hasMessageContaining("exceeds max-spend-micros");
        assertThatThrownBy(() -> new QualityProperties.Aux(true, "ops", 10, 1_000, 1_000, 4, 0, 0, 60_000, null))
                .hasMessageContaining("max-attempt-micros");
        assertThatThrownBy(() -> new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null, noAux, null, null,
                new QualityProperties.Cascade(true, 1, 1000, List.of(GROUP), "json-object", 30_000)))
                .hasMessageContaining("never charged to a tenant");
        assertThatThrownBy(() -> new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null, aux, null, null,
                new QualityProperties.Cascade(true, 1, 1000, List.of(), "json-object", 30_000)))
                .hasMessageContaining("cascade.groups");
        assertThatThrownBy(() -> new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null, aux, null, null,
                new QualityProperties.Cascade(true, 1, 0, List.of(GROUP), "json-object", 30_000)))
                .hasMessageContaining("max-stage-micros");
        assertThatThrownBy(() -> new QualityProperties(true, 10_000, 168, 60, 256, 20_000, 262_144, null, aux, null, null,
                new QualityProperties.Cascade(true, 1, 1000, List.of(GROUP), null, 30_000)))
                .hasMessageContaining("cascade.verifier is required");
        assertThatThrownBy(() -> new QualityProperties.Cascade(false, 2, 0, null, null, 30_000))
                .hasMessageContaining("max-escalations");
        assertThat(QualityProperties.defaults().cascade().enabled()).isFalse();
    }

    @Test
    void aCascadeGroupMustBeAQualityGuardedGroup() {
        Map<String, String> strategies = Map.of(GROUP, "quality-guarded", "plain", "priority");
        assertThatCode(() -> QualityCascade.requireQualityGroups(List.of(GROUP), strategies::get)).doesNotThrowAnyException();
        assertThatThrownBy(() -> QualityCascade.requireQualityGroups(List.of(GROUP, "plain"), strategies::get))
                .hasMessageContaining("'plain', which routes with 'priority'");
        assertThatThrownBy(() -> QualityCascade.requireQualityGroups(List.of("typo"), strategies::get))
                .hasMessageContaining("'typo', which is not a routing group");
    }

    /** Records every reserve and settle; settle is idempotent like the real ledger. */
    static final class FakeLedger implements AuxAllowance {
        record Settle(UUID attempt, Long micros, boolean possiblySent, String note) {
        }

        final List<String> reserved = new ArrayList<>();
        final List<Long> bounds = new ArrayList<>();
        final List<Settle> settled = new ArrayList<>();
        final Map<UUID, Boolean> open = new HashMap<>();
        String refuse;
        boolean uncertain;

        @Override
        public synchronized QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation, Long bound) {
            if (uncertain) {
                throw new QualityAuxLedger.UncertainAdmissionException(new RuntimeException("commit failed"));
            }
            if (refuse != null) {
                return new QualityAuxLedger.Refused(refuse);
            }
            if (bound == null) {
                return new QualityAuxLedger.Refused("unbounded");
            }
            bounds.add(bound);
            UUID id = UUID.randomUUID();
            reserved.add(kind + ":" + correlation);
            open.put(id, true);
            return new QualityAuxLedger.Admitted(id, 1_000);
        }

        @Override
        public synchronized boolean settle(UUID attemptId, Long actualMicros, boolean possiblySent, String note) {
            if (open.remove(attemptId) == null) {
                return false;
            }
            settled.add(new Settle(attemptId, actualMicros, possiblySent, note));
            return true;
        }
    }
}
