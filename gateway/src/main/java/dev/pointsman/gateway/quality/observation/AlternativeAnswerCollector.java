package dev.pointsman.gateway.quality.observation;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.ConnectionFailure;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.routing.LlmProvider;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * ALTERNATIVE-ANSWER generation (S6), a separate permission from decision-only observation: for a sampled share of
 * observed decisions where quality-guarded would have chosen a different QUALIFIED model, ask that model too - in the
 * background, never on the request path - and record only what it cost and whether it answered.
 *
 * <p>It exports the conversation to another provider and spends money, so it needs BOTH
 * {@code observation.alternative-answers} and payload consent, an enabled operator account (every attempt reserves
 * first), a bounded rate and a per-minute cap. Requests that declare tools are skipped. The answer's CONTENT is
 * discarded: it never becomes quality evidence, a learner observation, a cache entry or a test-set row, so it cannot
 * leak into training or a held-out evaluation. What it can support later is a separately designed paired evaluation.
 */
public class AlternativeAnswerCollector {

    public record Attempt(Instant at, String decisionId, String model, String status, Long latencyMs,
                          Integer completionTokens) {
    }

    private static final int BUFFER = 256;

    private final QualityProperties props;
    private final AuxAllowance ledger;
    private final Function<String, Optional<LlmProvider>> providers;
    private final ExecutorService executor;
    /** (model, response) -> observed cost in micro-USD, or null when it was not observed or the model is unpriced. */
    private final MeterRegistry meters;
    private final Supplier<RandomGenerator> rng;
    private final Supplier<Instant> clock;
    /** The live registry, for the target row's prices and output cap (review 07, R2). Null = unbounded = refused. */
    private volatile Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry = () -> null;

    public void setRegistry(Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry) {
        this.registry = registry;
    }

    /** C4: the one governed send; unwired = refused. */
    private volatile dev.pointsman.gateway.quality.auxiliary.AuxDispatch dispatch =
            dev.pointsman.gateway.quality.auxiliary.AuxDispatch.UNWIRED;

    public void setDispatch(dev.pointsman.gateway.quality.auxiliary.AuxDispatch dispatch) {
        this.dispatch = dispatch == null ? dev.pointsman.gateway.quality.auxiliary.AuxDispatch.UNWIRED : dispatch;
    }

    private final AtomicReference<Instant> minute = new AtomicReference<>(Instant.EPOCH);
    private final AtomicInteger inMinute = new AtomicInteger();
    private final Deque<Attempt> recent = new ArrayDeque<>(BUFFER);

    public AlternativeAnswerCollector(QualityProperties props, AuxAllowance ledger,
                                      Function<String, Optional<LlmProvider>> providers, ExecutorService executor,
                                      MeterRegistry meters,
                                      Supplier<RandomGenerator> rng, Supplier<Instant> clock) {
        this.props = props;
        this.ledger = ledger;
        this.providers = providers;
        this.executor = executor;
        this.meters = meters;
        this.rng = rng;
        this.clock = clock;
    }

    public boolean permitted() {
        return props.observation().alternativeAnswers() && props.judge().payloadConsent() && props.aux().enabled()
                && props.observation().alternativeRate() > 0 && props.observation().maxAlternativesPerMinute() > 0;
    }

    /** Called on the request thread by the observer: a draw, a cap check and a hand-off. Never blocks. */
    public void maybeCollect(String decisionId, RouteCandidate target, ChatCompletionRequest request) {
        if (!permitted()) {
            return;
        }
        if (request == null || (request.tools() != null && !request.tools().isEmpty())) {
            count("skipped_unsupported");
            return;
        }
        // R2: bound the request exactly as it would be sent - its output cap made explicit (the caller's, else the
        // row's maximum output). One that cannot be bounded is skipped BEFORE the draw, so it neither spends nor
        // consumes the per-minute allowance meant for attempts that can actually run.
        var snap = registry.get();
        var entry = snap == null ? null : snap.entry(target.model());
        ChatCompletionRequest alt = dev.pointsman.gateway.quality.auxiliary.AuxBounds.withEnforcedCap(
                new ChatCompletionRequest(target.model(), request.messages(), request.maxTokens(), request.temperature(),
                        false), entry);
        // C5: the narrow supported contract (adapter, request form, pricing) - outside it, never sent
        var quoting = dev.pointsman.gateway.quality.auxiliary.AuxBounds.quote(dev.pointsman.gateway.quality.auxiliary.AuxBounds.adapterOf(snap, target.providerName()),
                java.util.Set.copyOf(props.aux().boundedAdapters()), entry, alt);
        if (quoting.quote() == null) {
            count("skipped_unbounded");
            return;
        }
        var quote = quoting.quote();
        if (rng.get().nextDouble() >= props.observation().alternativeRate()) {
            return;
        }
        if (!admitMinute()) {
            count("skipped_rate_limited");
            return;
        }
        executor.submit(() -> run(decisionId, target, alt, quote));
    }

    private boolean admitMinute() {
        Instant now = clock.get().truncatedTo(ChronoUnit.MINUTES);
        Instant held = minute.get();
        if (!now.equals(held) && minute.compareAndSet(held, now)) {
            inMinute.set(0);
        }
        return inMinute.incrementAndGet() <= props.observation().maxAlternativesPerMinute();
    }

    void run(String decisionId, RouteCandidate target, ChatCompletionRequest alt, dev.pointsman.gateway.quality.auxiliary.AuxBounds.Quote quote) {
        Optional<LlmProvider> provider = providers.apply(target.providerName());
        if (provider.isEmpty()) {
            record(decisionId, target.model(), "skipped_no_provider", null, null);
            return;
        }
        QualityAuxLedger.Result r;
        try {
            r = ledger.reserve(QualityAuxAttempt.Kind.ALTERNATIVE, decisionId == null ? "none" : decisionId, quote);
        } catch (QualityAuxLedger.UncertainAdmissionException uncertain) {
            r = new QualityAuxLedger.Refused("admission_uncertain");   // D1: never dispatch on an unknown admission
        }
        if (!(r instanceof QualityAuxLedger.Admitted admitted)) {
            record(decisionId, target.model(), "refused_" + ((QualityAuxLedger.Refused) r).reason(), null, null);
            return;
        }
        long t0 = System.nanoTime();
        Future<ChatCompletionResponse> call = executor.submit(() -> dispatch.complete(provider.get(), target, alt));
        try {
            ChatCompletionResponse response = call.get(props.judge().timeoutMs(), TimeUnit.MILLISECONDS);
            Long micros = quote.actualMicros(response == null ? null : response.usage());   // at the admitted rates
            ledger.settle(admitted.attemptId(), micros, true, micros == null ? "usage_unknown" : null);
            record(decisionId, target.model(), "answered", (System.nanoTime() - t0) / 1_000_000,
                    response == null || response.usage() == null ? null : response.usage().completionTokens());
            // The content is deliberately dropped here.
        } catch (TimeoutException e) {
            call.cancel(true);
            ledger.settle(admitted.attemptId(), null, true, "alternative_timeout");
            record(decisionId, target.model(), "timed_out", null, null);
        } catch (java.util.concurrent.ExecutionException e) {
            boolean notSent = ConnectionFailure.nothingWasSent(e.getCause());
            ledger.settle(admitted.attemptId(), null, !notSent, notSent ? "alternative_not_sent" : "alternative_failed");
            record(decisionId, target.model(), "failed", null, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ledger.settle(admitted.attemptId(), null, true, "alternative_interrupted");
            record(decisionId, target.model(), "interrupted", null, null);
        }
    }

    private void record(String decisionId, String model, String status, Long latencyMs, Integer tokens) {
        count(status);
        synchronized (recent) {
            if (recent.size() == BUFFER) recent.removeFirst();
            recent.addLast(new Attempt(clock.get(), decisionId, model, status, latencyMs, tokens));
        }
    }

    public List<Attempt> recent() {
        synchronized (recent) {
            return new ArrayList<>(recent);
        }
    }

    private void count(String status) {
        meters.counter("pointsman.quality.alternative", "status", status.startsWith("refused_") ? "refused" : status).increment();
    }
}
