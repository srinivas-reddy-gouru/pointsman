package dev.pointsman.gateway.routing.jev;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.List;
import java.util.UUID;

/** Opt-in task classification followed by an operator model ranking; never widens eligibility. */
public final class JevStrategy implements RoutingStrategy {
    public static final String NAME = "jev";
    private final JevProperties p;
    private final JevClassifier classifier;
    private final MeterRegistry meters;

    public JevStrategy(JevProperties p, JevClassifier classifier, MeterRegistry meters) {
        this.p = p;this.classifier = classifier;this.meters = meters;
    }

    @Override public String name() { return NAME; }

    @Override public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        try {
            if (!p.enabled()) return decision(candidates.getFirst(), "disabled");
            if (!p.allowedTenants().contains(context.tenantId())) return decision(candidates.getFirst(), "tenant_not_allowed");
            if (candidates.stream().map(RouteCandidate::model).distinct().count() <= 1)
                return decision(candidates.getFirst(), "single_model");
            JevAssessment assessment;
            if (context.taskType() != null) {
                if (!JevAssessment.TASKS.contains(context.taskType()) || context.taskType().equals("unknown"))
                    return decision(candidates.getFirst(), "invalid_hint");
                assessment = new JevAssessment(context.taskType(), "hint");
            } else if (context.jevMemo() != null) {
                assessment = context.jevMemo().once(() -> classifier.classify(context.messages()));
            } else assessment = classifier.classify(context.messages());
            if (assessment.task() == null) return decision(candidates.getFirst(), assessment.reason());
            List<String> ranking = p.taskModels().get(assessment.task());
            if (ranking != null) {
                for (String model : ranking) {
                    RouteCandidate candidate = candidates.stream().filter(c -> model.equals(c.model())).findFirst().orElse(null);
                    if (candidate != null) return decision(candidate, assessment.reason() + "_" + assessment.task());
                }
            }
            return decision(candidates.getFirst(), "no_task_match");
        } catch (RuntimeException ignored) {
            return decision(candidates.getFirst(), "selection_error");
        }
    }

    private RoutingDecision decision(RouteCandidate candidate, String reason) {
        meters.counter("pointsman.jev.decisions", "reason", reason).increment();
        return new RoutingDecision(candidate, UUID.randomUUID().toString(), NAME, null,
                "jev_" + JevClassifier.QUESTION_VERSION + "_" + reason);
    }
}
