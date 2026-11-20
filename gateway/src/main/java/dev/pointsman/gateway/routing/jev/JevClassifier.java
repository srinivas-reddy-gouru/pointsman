package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatMessage;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Bounded remote assessment. No prompt, credential or remote error body is logged.
 *
 * <p>The protocol ({@link JevProtocol}) decides what is sent and whether the reply is valid; this
 * class owns the admission bounds, the transport call, the policy on a valid answer (abstain on
 * {@code unknown} or low confidence) and the telemetry. Two populations are kept apart in the
 * counters: {@code pointsman.jev.calls} is every ADMITTED attempt (the dependency's load);
 * {@code pointsman.jev.invocations{outcome,reason}} is every entry to {@link #classify}, including
 * the skips and refusals that never reached the wire. A per-tier {@code pointsman.jev.decisions}
 * count can exceed both, because one request's memoised assessment serves every tier.
 *
 * <p>Breaker health: a valid answer keeps the dependency healthy even when policy abstains on it;
 * only a non-200, an invalid body or a transport failure counts against it.
 */
public final class JevClassifier {
    static final String QUESTION_VERSION = JevProtocol.QUESTION_VERSION;
    private final JevProperties p;
    private final JevProtocol protocol;
    private final JevTransport transport;
    private final MeterRegistry meters;
    private final JevAdmission admission;

    public JevClassifier(JevProperties p, JevTransport transport, ObjectMapper json, MeterRegistry meters) {
        this(p, transport, json, meters, System::nanoTime);
    }

    JevClassifier(JevProperties p, JevTransport transport, ObjectMapper json, MeterRegistry meters, LongSupplier clock) {
        this.p = p;
        this.transport = transport;
        this.meters = meters;
        this.protocol = JevProtocol.of(json, p);
        this.admission = new JevAdmission(p, clock);
    }

    public JevAssessment classify(List<ChatMessage> messages) {
        JevAssessment out = assess(messages);
        meters.counter("pointsman.jev.invocations",
                "outcome", out.code().category().label(), "reason", out.reason()).increment();
        return out;
    }

    private JevAssessment assess(List<ChatMessage> messages) {
        JevProtocol.Encoded encoded = protocol.encode(messages);
        if (encoded instanceof JevProtocol.Skip skip) return JevAssessment.fallback(skip.reason());
        byte[] payload = ((JevProtocol.Payload) encoded).bytes();
        JevAdmission.Result admitted = admission.enter();
        if (admitted.ticket() == null) return JevAssessment.fallback(JevReason.fromLabel(admitted.refusal()));
        boolean healthy = false;
        boolean usageKnown = false;
        long started = System.nanoTime();
        meters.counter("pointsman.jev.calls").increment();
        try {
            JevTransport.Reply reply = transport.exchange(payload);
            if (reply.status() != 200) return JevAssessment.fallback(JevReason.forUpstreamStatus(reply.status()));
            if (reply.body() == null || reply.body().length > p.maxResponseBytes()) {
                return JevAssessment.fallback(JevReason.RESPONSE_LIMIT);
            }
            JevProtocol.Decoded decoded = protocol.decode(reply.body());
            if (decoded.usage() != null) {
                meters.counter("pointsman.jev.input.tokens").increment(decoded.usage().inputTokens());
                usageKnown = true;
            }
            if (!decoded.valid()) return JevAssessment.fallback(decoded.problem());
            JevProtocol.Answer answer = decoded.answer();
            meters.summary("pointsman.jev.confidence").record(answer.confidence());
            healthy = true;   // the dependency answered within contract; what follows is policy
            if (answer.task().equals("unknown")) return JevAssessment.fallback(JevReason.UNKNOWN_TASK);
            if (answer.confidence() < p.minimumConfidence()) return JevAssessment.fallback(JevReason.LOW_CONFIDENCE);
            return JevAssessment.classified(answer.task(), JevReason.CLASSIFIED);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return JevAssessment.fallback(JevReason.INTERRUPTED);
        } catch (Exception failure) {
            return JevAssessment.fallback(JevFailures.classify(failure));
        } finally {
            admission.finish(admitted.ticket(), healthy);
            if (!usageKnown) meters.counter("pointsman.jev.usage.unverified").increment();
            meters.timer("pointsman.jev.duration").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }
}
