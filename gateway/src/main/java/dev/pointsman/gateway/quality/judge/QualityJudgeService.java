package dev.pointsman.gateway.quality.judge;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ConnectionFailure;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.AuxAllowance;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import dev.pointsman.gateway.routing.LlmProvider;
import io.micrometer.core.instrument.MeterRegistry;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Runs ONE judge assessment, outside the request path, under every bound the packet requires.
 *
 * <ul>
 *   <li>Off unless {@code pointsman.quality.judge.enabled} AND payload consent: zero calls otherwise.</li>
 *   <li>The judge never assesses its own answer (judge model == served model is skipped).</li>
 *   <li>Every call reserves against the operator-funded auxiliary account first; a refusal means no call.</li>
 *   <li>The call goes to the provider ADAPTER directly - never through the router, so it cannot be cached, laddered,
 *       rewarded, audited, judged again or charged to a tenant. No tools are offered.</li>
 *   <li>Concurrency is bounded per instance; the deadline is enforced; a timeout after the send keeps the reserved
 *       amount as UNKNOWN exposure (no refund); a proven-unsent failure releases it.</li>
 *   <li>The output passes {@link JudgeVerdictParser} or is UNKNOWN. A judge verdict is a PROXY.</li>
 * </ul>
 */
public class QualityJudgeService {

    public enum Status { COMPLETED, ABSTAINED, MALFORMED, FAILED, TIMED_OUT, SKIPPED_DISABLED, SKIPPED_SELF,
        SKIPPED_BUDGET, SKIPPED_BUSY, SKIPPED_NO_PROVIDER }

    public record Outcome(Status status, JudgeVerdictParser.Verdict verdict, String detail) {
        public static Outcome of(Status s, String detail) {
            return new Outcome(s, null, detail);
        }
    }

    /** Prices a judge call from its usage; null = usage unknown (the cost stays UNKNOWN exposure). */
    public interface CostOf {
        BigDecimal micros(ChatCompletionResponse response);
    }

    private final QualityProperties.Judge judge;
    private final AuxAllowance ledger;
    private final Function<String, Optional<LlmProvider>> providers;
    private final ExecutorService executor;
    private final Semaphore slots;
    private final CostOf cost;
    private final MeterRegistry meters;
    /** The live registry, for the judge row's prices and output cap (review 07, R2: the reservation is the call's
     *  own bound). Null in a fixture = every judge call is unbounded and refused. */
    private volatile java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry = () -> null;

    public void setRegistry(java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry) {
        this.registry = registry;
    }

    public QualityJudgeService(QualityProperties props, AuxAllowance ledger,
                               Function<String, Optional<LlmProvider>> providers, ExecutorService executor, CostOf cost,
                               MeterRegistry meters) {
        this.judge = props.judge();
        this.ledger = ledger;
        this.providers = providers;
        this.executor = executor;
        this.slots = new Semaphore(Math.max(1, props.judge().maxConcurrent()));
        this.cost = cost;
        this.meters = meters;
    }

    public boolean active() {
        return judge.enabled() && judge.payloadConsent();
    }

    public Outcome assess(EvidencePayload payload) {
        Outcome o = run(payload);
        meters.counter("pointsman.quality.judge", "status", o.status().name().toLowerCase(java.util.Locale.ROOT)).increment();
        return o;
    }

    private Outcome run(EvidencePayload payload) {
        if (!active() || payload == null) {
            return Outcome.of(Status.SKIPPED_DISABLED, "judge disabled or payload consent absent");
        }
        if (judge.model().equals(payload.servedModel())) {
            return Outcome.of(Status.SKIPPED_SELF, "the judge model served this answer; it never assesses itself");
        }
        Optional<LlmProvider> provider = providers.apply(judge.provider());
        if (provider.isEmpty()) {
            return Outcome.of(Status.SKIPPED_NO_PROVIDER, "configured judge provider is not registered");
        }
        if (!slots.tryAcquire()) {
            return Outcome.of(Status.SKIPPED_BUSY, "judge concurrency bound reached");
        }
        try {
            ChatCompletionRequest request = new ChatCompletionRequest(judge.model(), List.of(
                    new ChatMessage("system", JudgePrompt.SYSTEM), new ChatMessage("user", JudgePrompt.user(payload))),
                    64, 0.0, false);
            // R2: reserve THIS call's upper bound (the exact request below, its 64-token cap, the judge row's prices);
            // an unpriced judge cannot be bounded and is not called.
            var snap = registry.get();
            Long bound = dev.pointsman.gateway.quality.auxiliary.AuxBounds.upperBoundMicros(
                    snap == null ? null : snap.entry(judge.model()), request);
            QualityAuxLedger.Result reservation = ledger.reserve(QualityAuxAttempt.Kind.JUDGE, payload.decisionId(), bound);
            if (!(reservation instanceof QualityAuxLedger.Admitted admitted)) {
                return Outcome.of(Status.SKIPPED_BUDGET, ((QualityAuxLedger.Refused) reservation).reason());
            }
            Future<ChatCompletionResponse> call = executor.submit(() -> provider.get().complete(request));
            ChatCompletionResponse response;
            try {
                response = call.get(judge.timeoutMs(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                call.cancel(true);
                ledger.settle(admitted.attemptId(), null, true, "judge_timeout");
                return Outcome.of(Status.TIMED_OUT, "judge exceeded " + judge.timeoutMs() + " ms; cost kept as unknown exposure");
            } catch (java.util.concurrent.ExecutionException e) {
                boolean notSent = ConnectionFailure.nothingWasSent(e.getCause());
                ledger.settle(admitted.attemptId(), null, !notSent, notSent ? "judge_not_sent" : "judge_failed");
                return Outcome.of(Status.FAILED, e.getCause() == null ? "error" : e.getCause().getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ledger.settle(admitted.attemptId(), null, true, "judge_interrupted");
                return Outcome.of(Status.FAILED, "interrupted");
            }
            BigDecimal micros = cost.micros(response);
            ledger.settle(admitted.attemptId(), micros == null ? null : micros.longValue(), true,
                    micros == null ? "usage_unknown" : null);
            String raw = response == null || response.choices() == null || response.choices().isEmpty()
                    || response.choices().get(0).message() == null ? null : response.choices().get(0).message().content();
            return JudgeVerdictParser.parse(raw)
                    .map(v -> v.outcome() == dev.pointsman.gateway.quality.QualityOutcome.UNKNOWN
                            ? new Outcome(Status.ABSTAINED, v, "judge abstained")
                            : new Outcome(Status.COMPLETED, v, null))
                    .orElse(Outcome.of(Status.MALFORMED, "judge output was not the one allowed JSON shape"));
        } finally {
            slots.release();
        }
    }
}
