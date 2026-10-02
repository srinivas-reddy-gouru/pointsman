package dev.pointsman.gateway.quality.cascade;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.ConnectionFailure;
import dev.pointsman.gateway.exception.QualityCascadeRefusedException;
import dev.pointsman.gateway.exception.QualityCascadeUnsupportedException;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The BOUNDED CASCADE (S7, experimental, off by default): for a listed quality-guarded group on the synchronous path,
 * the routed answer is HELD - never written - until a deterministic {@link CascadeVerifier} accepts it. On reject or
 * abstain, exactly one escalation to the profile's first baseline model runs, funded by the operator account, and its
 * answer is released only if the same verifier accepts it. Every other path is a declared refusal
 * ({@link QualityCascadeRefusedException}); the state machine is drawn on {@link CascadeOutcome}.
 *
 * <p>Billing, stated once: the PRIMARY stage is the tenant's request and settles to the tenant exactly as any
 * completed call does, released or not. The ESCALATION stage is extra work the gateway chose to do and is reserved
 * and settled on the operator account ({@link QualityAuxAttempt.Kind#CASCADE}), correlated by the decision id; it is
 * never charged to a tenant. An escalation whose cost cannot be bounded in advance is not attempted.
 *
 * <p>Eligibility is reused, not re-derived (review 07, R1): the escalation target must be permitted by the request's
 * own {@link QualityRouteConstraint}, pass the router's own per-hop destination test for THIS caller and THIS request
 * ({@link DestinationGate}, the fallback ladder's Gate-2 + health against the request's pinned admission context), and
 * its registry row must be the one admission pinned. The cost reserved is that attempt's own upper bound, computed
 * from the outbound request as it is sent, with its output cap made explicit ({@code AuxBounds}, R2). The escalated
 * answer passes the same output guardrails as the primary did. There is no loop and no model judge.
 */
public class QualityCascade {

    private static final Logger log = LoggerFactory.getLogger(QualityCascade.class);

    /** What a release carries to the exit. */
    public record Released(ChatCompletionResponse response, CascadeOutcome outcome, String primaryModel,
                           String servedModel, UUID escalationAttempt) {
        public boolean escalated() {
            return outcome == CascadeOutcome.ESCALATED_ACCEPTED;
        }

        /** {@code X-Quality-Cascade}: the terminal state, how many provider stages ran, and what the acceptance means
         *  ({@code check=format}: shape, not correctness - review 07, R7). */
        public String header() {
            return outcome.token() + "; stages=" + (escalated() ? 2 : 1) + "; check=" + CascadeVerifier.CHECK;
        }
    }

    private final QualityProperties props;
    private final CascadeVerifier verifier;
    private final AuxAllowance ledger;
    private final Function<String, Optional<LlmProvider>> providers;
    private final Supplier<RegistrySnapshot> registry;
    private final DestinationGate gate;
    /** C4: the one governed send (breaker admission, pool-selected key, outbound accounting). */
    private volatile dev.pointsman.gateway.quality.auxiliary.AuxDispatch dispatch =
            dev.pointsman.gateway.quality.auxiliary.AuxDispatch.UNWIRED;

    public void setDispatch(dev.pointsman.gateway.quality.auxiliary.AuxDispatch dispatch) {
        this.dispatch = dispatch == null ? dev.pointsman.gateway.quality.auxiliary.AuxDispatch.UNWIRED : dispatch;
    }
    private final ExecutorService executor;
    private final MeterRegistry meters;

    /** The router's per-hop destination test (FallbackLadder::destinationViolation): null = dispatchable. */
    @FunctionalInterface
    public interface DestinationGate {
        String violation(dev.pointsman.gateway.routing.PipelineContext pipeline, RouteCandidate candidate);
    }

    public QualityCascade(QualityProperties props, AuxAllowance ledger, Function<String, Optional<LlmProvider>> providers,
                          Supplier<RegistrySnapshot> registry, DestinationGate gate, ExecutorService executor,
                          MeterRegistry meters) {
        this.props = props;
        this.verifier = CascadeVerifier.parse(props.cascade().verifier());
        this.ledger = ledger;
        this.providers = providers;
        this.registry = registry;
        this.gate = gate;
        this.executor = executor;
        this.meters = meters;
    }

    /**
     * Startup check: every cascade group must exist and route with {@code quality-guarded}. Anything else would boot
     * as a verifier gate with no constraint and no baseline to escalate to - a cascade in name only - so it refuses
     * by name instead. {@code strategyOf} answers a group's configured strategy (canonical), or null when no such
     * group exists.
     */
    public static void requireQualityGroups(java.util.List<String> groups, Function<String, String> strategyOf) {
        for (String g : groups) {
            String strategy = strategyOf.apply(g);
            if (!dev.pointsman.gateway.routing.strategy.RoutingStrategies.QUALITY_GUARDED.equals(strategy)) {
                throw new IllegalStateException("pointsman.quality.cascade.groups names '" + g + "', which "
                        + (strategy == null ? "is not a routing group" : "routes with '" + strategy + "'")
                        + "; the cascade applies only to quality-guarded groups");
            }
        }
    }

    public boolean applies(String group) {
        return props.enabled() && props.cascade().enabled() && group != null && props.cascade().groups().contains(group);
    }

    /** At the door, before any provider call: a stream or a tool-declaring request cannot be verified first. */
    public void refuseUnsupported(ChatCompletionRequest request) {
        if (request == null || !applies(request.model())) {
            return;
        }
        if (request.isStreaming()) {
            count("refused_unsupported_stream");
            throw new QualityCascadeUnsupportedException(request.model(), "stream");
        }
        if (request.tools() != null && !request.tools().isEmpty()) {
            count("refused_unsupported_tools");
            throw new QualityCascadeUnsupportedException(request.model(), "tools");
        }
    }

    /**
     * Decide what, if anything, is released for a held primary answer. Returns only a release; every refusal throws.
     *
     * @param group       the route key (a listed cascade group)
     * @param pipeline    the request's pinned admission context (A*, requirements, registry snapshot)
     * @param request     the request as the primary stage received it (after input guardrails)
     * @param constraint  the request's quality constraint, or null if routing attached none
     * @param primary     the primary stage's answer, after output guardrails, not yet written anywhere
     * @param outputGuard the same output guardrails, for the escalated answer
     */
    public Released run(String group, dev.pointsman.gateway.routing.PipelineContext pipeline, ChatCompletionRequest request,
                        QualityRouteConstraint constraint, ChatCompletionResponse primary,
                        UnaryOperator<ChatCompletionResponse> outputGuard) {
        String primaryModel = primary == null ? null : primary.model();
        CascadeVerifier.Verdict first;
        try {
            first = verifier.verify(primary);
        } catch (RuntimeException e) {
            return refuse(group, CascadeOutcome.VERIFIER_FAILED, e);
        }
        if (first == CascadeVerifier.Verdict.ACCEPT) {
            return release(new Released(primary, CascadeOutcome.PRIMARY_ACCEPTED, primaryModel, primaryModel, null));
        }
        String target = constraint == null || constraint.baselineChain().isEmpty() ? null : constraint.baselineChain().get(0);
        if (target == null || constraint.qualified().isEmpty() || "baseline".equals(constraint.classify(primaryModel))
                || target.equals(primaryModel)) {
            return refuse(group, CascadeOutcome.NO_ESCALATION, null);
        }
        RegistrySnapshot snapshot = registry.get();
        RegistrySnapshot.ModelEntry entry = snapshot == null ? null : snapshot.entry(target);
        if (entry == null) {
            return refuse(group, CascadeOutcome.ESCALATION_UNAVAILABLE, null);
        }
        RouteCandidate candidate = RouteCandidate.of(entry.provider(), target);
        if (!constraint.permits(candidate)) {
            return refuse(group, CascadeOutcome.ESCALATION_NOT_ELIGIBLE, null);
        }
        // R1: the SAME destination test the router applies on every hop, for this caller and this request.
        String violation = gate.violation(pipeline, candidate);
        if (violation != null) {
            log.info("[quality-cascade] escalation to '{}' refused: {}", target, violation);
            return refuse(group, violation.startsWith("unhealthy") ? CascadeOutcome.ESCALATION_UNAVAILABLE
                    : CascadeOutcome.ESCALATION_NOT_ELIGIBLE, null);
        }
        // the row admission pinned is the row that answers: a registry change in between is a different destination
        RegistrySnapshot.ModelEntry pinned = pipeline.snapshot() == null ? null : pipeline.snapshot().models().get(target);
        if (!dev.pointsman.gateway.quality.policy.RegistryDigests.of(pinned)
                .equals(dev.pointsman.gateway.quality.policy.RegistryDigests.of(entry))) {
            return refuse(group, CascadeOutcome.ESCALATION_UNAVAILABLE, null);
        }
        Optional<LlmProvider> provider = providers.apply(entry.provider());
        if (provider.isEmpty()) {
            return refuse(group, CascadeOutcome.ESCALATION_UNAVAILABLE, null);
        }
        // R2/C5: quote THE request that is sent - its output cap made explicit - under the narrow supported contract;
        // an unsupported adapter, form or pricing is refused here, before anything is reserved or sent.
        ChatCompletionRequest outbound = dev.pointsman.gateway.quality.auxiliary.AuxBounds.withEnforcedCap(
                request.withModel(target), entry);
        if (outbound == null) {
            return refuse(group, CascadeOutcome.ESCALATION_UNBOUNDED, null);
        }
        var quoting = dev.pointsman.gateway.quality.auxiliary.AuxBounds.quote(
                dev.pointsman.gateway.quality.auxiliary.AuxBounds.adapterOf(snapshot, entry.provider()),
                java.util.Set.copyOf(props.aux().boundedAdapters()), entry, outbound);
        if (quoting.quote() == null) {
            log.info("[quality-cascade] escalation outside the supported cost contract: {}", quoting.unsupported());
            return refuse(group, CascadeOutcome.ESCALATION_UNSUPPORTED, null);
        }
        var quote = quoting.quote();
        if (quote.boundMicros() > props.cascade().maxStageMicros()) {
            return refuse(group, CascadeOutcome.ESCALATION_OVER_CEILING, null);
        }
        String correlation = constraint.decisionId() == null ? "none" : constraint.decisionId();
        QualityAuxLedger.Result r;
        try {
            r = ledger.reserve(QualityAuxAttempt.Kind.CASCADE, correlation, quote);
        } catch (QualityAuxLedger.UncertainAdmissionException uncertain) {
            // D1: the admission may or may not have committed - never dispatch on an unknown admission
            r = new QualityAuxLedger.Refused("admission_uncertain");
        }
        if (!(r instanceof QualityAuxLedger.Admitted admitted)) {
            log.info("[quality-cascade] escalation not funded: {}", ((QualityAuxLedger.Refused) r).reason());
            return refuse(group, CascadeOutcome.ESCALATION_UNFUNDED, null);
        }
        ChatCompletionResponse escalated = call(admitted.attemptId(), provider.get(), candidate, outbound, quote);
        if (escalated == null) {
            return refuse(group, CascadeOutcome.ESCALATION_FAILED, null);
        }
        ChatCompletionResponse guarded = outputGuard.apply(escalated);   // a block propagates as its own refusal
        CascadeVerifier.Verdict last;
        try {
            last = verifier.verify(guarded);
        } catch (RuntimeException e) {
            return refuse(group, CascadeOutcome.VERIFIER_FAILED, e);
        }
        return switch (last) {
            case ACCEPT -> release(new Released(guarded, CascadeOutcome.ESCALATED_ACCEPTED, primaryModel,
                    guarded.model() == null ? target : guarded.model(), admitted.attemptId()));
            case REJECT -> refuse(group, CascadeOutcome.FINAL_REJECTED, null);
            case ABSTAIN -> refuse(group, CascadeOutcome.FINAL_ABSTAINED, null);
        };
    }

    /** One escalation call, settled on the operator account whatever happens; null when no answer came back. */
    private ChatCompletionResponse call(UUID attemptId, LlmProvider provider, RouteCandidate candidate,
                                        ChatCompletionRequest escalation,
                                        dev.pointsman.gateway.quality.auxiliary.AuxBounds.Quote quote) {
        Future<ChatCompletionResponse> future;
        try {
            // C4: one governed send on the worker thread (the selected key rides MDC there), never a bare adapter call
            future = executor.submit(() -> dispatch.complete(provider, candidate, escalation));
        } catch (RuntimeException e) {
            ledger.settle(attemptId, null, false, "cascade_not_submitted");
            return null;
        }
        try {
            ChatCompletionResponse response = future.get(props.cascade().escalationTimeoutMs(), TimeUnit.MILLISECONDS);
            // C5: priced at the rates this attempt was ADMITTED at, never re-read from the live registry
            Long micros = quote.actualMicros(response == null ? null : response.usage());
            ledger.settle(attemptId, micros, true, micros == null ? "usage_unknown" : null);
            return response;
        } catch (TimeoutException e) {
            future.cancel(true);
            ledger.settle(attemptId, null, true, "cascade_timeout");
        } catch (ExecutionException e) {
            boolean notSent = ConnectionFailure.nothingWasSent(e.getCause());
            ledger.settle(attemptId, null, !notSent, notSent ? "cascade_not_sent" : "cascade_failed");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            ledger.settle(attemptId, null, true, "cascade_interrupted");
        }
        return null;
    }

    private Released release(Released released) {
        count(released.outcome().token());
        log.info("[quality-cascade] {} primary={} served={}", released.outcome().token(), released.primaryModel(),
                released.servedModel());
        return released;
    }

    private Released refuse(String group, CascadeOutcome outcome, RuntimeException cause) {
        count(outcome.token());
        if (cause != null) {
            log.warn("[quality-cascade] verifier threw for group '{}' ({}); nothing released",
                    group, cause.getClass().getSimpleName());
        } else {
            log.info("[quality-cascade] {} group='{}'; nothing released", outcome.token(), group);
        }
        throw new QualityCascadeRefusedException(group, outcome.token());
    }

    private void count(String outcome) {
        if (meters != null) {
            meters.counter("pointsman.quality.cascade", "outcome", outcome, "check", CascadeVerifier.CHECK).increment();
        }
    }
}
