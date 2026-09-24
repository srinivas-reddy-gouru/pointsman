package dev.pointsman.gateway.routing.jev;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Opt-in task classification followed by an operator model ranking; never widens eligibility.
 *
 * <p>The candidates handed in have already passed every filter; this strategy only chooses among
 * them, and a ranking entry that names a model not in the list is simply skipped. On every
 * abstention, refusal, failure or skip the FIRST candidate is chosen - the same answer
 * {@code priority} would give - and the reason rides the decision's provenance as
 * {@code jev_task-v1_<reason>}.
 *
 * <p>Versions ride the structured decision event, never a prompt: the pinned model, the question
 * version and {@link #rankingVersion()} - a digest of the operator's task-to-model ranking, so an
 * offline reader can tell which policy a decision was made under after the ranking changes.
 */
public final class JevStrategy implements RoutingStrategy {
    public static final String NAME = "jev";
    private static final Logger log = LoggerFactory.getLogger(JevStrategy.class);

    private final JevProperties p;
    private final JevClassifier classifier;
    private final MeterRegistry meters;
    private final String rankingVersion;

    public JevStrategy(JevProperties p, JevClassifier classifier, MeterRegistry meters) {
        this.p = p;
        this.classifier = classifier;
        this.meters = meters;
        this.rankingVersion = rankingVersion(p.taskModels());
        // "The strategy bean exists" as a series, so an alert can tell enabled-and-silent from off.
        Gauge.builder("pointsman.jev.enabled", () -> 1)
                .description("1 while the Jev strategy bean is wired (pointsman.jev.enabled=true)")
                .register(meters);
    }

    @Override public String name() { return NAME; }

    /** {@code r} + the first 12 hex of SHA-256 over the ranking in canonical (sorted-key) form. */
    public String rankingVersion() { return rankingVersion; }

    public static String rankingVersion(Map<String, List<String>> taskModels) {
        StringBuilder canonical = new StringBuilder();
        new TreeMap<>(taskModels == null ? Map.<String, List<String>>of() : taskModels)
                .forEach((task, models) -> canonical.append(task).append('=').append(String.join(",", models)).append(';'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return "r" + HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        try {
            RouteCandidate first = candidates.getFirst();
            if (!p.enabled()) return decision(first, first, JevReason.DISABLED, null);
            if (!p.allowedTenants().contains(context.tenantId())) {
                return decision(first, first, JevReason.TENANT_NOT_ALLOWED, null);
            }
            if (candidates.stream().map(RouteCandidate::model).distinct().count() <= 1) {
                return decision(first, first, JevReason.SINGLE_MODEL, null);
            }
            JevAssessment assessment;
            if (context.taskType() != null) {
                if (!JevAssessment.TASKS.contains(context.taskType()) || context.taskType().equals("unknown")) {
                    return decision(first, first, JevReason.INVALID_HINT, null);
                }
                assessment = JevAssessment.classified(context.taskType(), JevReason.HINT);
            } else if (context.jevMemo() != null) {
                assessment = context.jevMemo().once(() -> classifier.classify(context.messages()));
            } else {
                assessment = classifier.classify(context.messages());
            }
            if (assessment.task() == null) return decision(first, first, assessment.code(), null);
            List<String> ranking = p.taskModels().get(assessment.task());
            if (ranking != null) {
                for (String model : ranking) {
                    RouteCandidate candidate = candidates.stream().filter(c -> model.equals(c.model())).findFirst().orElse(null);
                    if (candidate != null) return decision(candidate, first, assessment.code(), assessment.task());
                }
            }
            return decision(first, first,
                    assessment.code() == JevReason.HINT ? JevReason.HINT_NO_TASK_MATCH : JevReason.NO_TASK_MATCH, null);
        } catch (RuntimeException ignored) {
            RouteCandidate first = candidates.getFirst();
            return decision(first, first, JevReason.SELECTION_ERROR, null);
        }
    }

    private RoutingDecision decision(RouteCandidate candidate, RouteCandidate first, JevReason reason, String task) {
        String label = task == null ? reason.label() : reason.label() + "_" + task;
        meters.counter("pointsman.jev.decisions", "reason", label).increment();
        // Did the classification MOVE the choice? "ranked" = a ranking put a candidate ahead of the
        // one priority would have taken; "first" = the same answer priority gives (every fallback,
        // and a ranking whose top eligible model is already first). The panel that answers "is
        // this feature doing anything" reads this, not the reason histogram.
        meters.counter("pointsman.jev.selection", "effect", candidate == first ? "first" : "ranked").increment();
        String decisionId = UUID.randomUUID().toString();
        // The structured event: bounded ids and versions only - the conversation never appears.
        // INFO when a ranking was applied (the feature acted, and the versions it acted under are
        // what an operator reads back); every fallback already rides provenance and is DEBUG here,
        // so an abstaining classifier does not turn the request log into one line per request.
        if (reason.category() == JevReason.Category.CLASSIFIED) {
            log.info("jev decision id={} reason={} task={} model={} question={} ranking={} arm={}",
                    decisionId, reason.label(), task, p.model(), JevProtocol.QUESTION_VERSION, rankingVersion, candidate.id());
        } else if (log.isDebugEnabled()) {
            log.debug("jev decision id={} reason={} model={} question={} ranking={} arm={}",
                    decisionId, reason.label(), p.model(), JevProtocol.QUESTION_VERSION, rankingVersion, candidate.id());
        }
        return new RoutingDecision(candidate, decisionId, NAME, null,
                "jev_" + JevProtocol.QUESTION_VERSION + "_" + label);
    }
}
