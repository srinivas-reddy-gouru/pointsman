package dev.pointsman.gateway.quality.observation;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.exception.QualityPolicyUnavailableException;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.routing.DecisionObserver;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * DECISION-ONLY observation (S6): for a group that does NOT use quality-guarded but has a profile in the active
 * policy, record what quality-guarded WOULD have chosen from the same filtered candidates - and change nothing. The
 * served model, the response, the tenant's bill and every learner are untouched: this runs after the decision is
 * final, holds no reference to the request path's outcome, and writes only to a bounded in-memory buffer and metrics.
 *
 * <p>It never makes a remote call: a group with any Jev-sourced profile is skipped (observing it would export the
 * conversation to the classifier), and exploration in the would-be choice is ignored (the cost-first answer is what
 * is recorded). Alternative ANSWERS are a separate, paid permission ({@link AlternativeAnswerCollector}).
 */
public class QualityDecisionObserver implements DecisionObserver {

    public record Observation(Instant at, String group, String served, String wouldServe, String wouldState,
                              Long policyVersion, String profile) {
    }

    private static final int BUFFER = 256;

    private final QualityPolicySnapshot snapshot;
    private final QualityGuardedStrategy strategy;
    private final MeterRegistry meters;
    private final AlternativeAnswerCollector alternatives;
    private final Deque<Observation> recent = new ArrayDeque<>(BUFFER);

    public QualityDecisionObserver(QualityPolicySnapshot snapshot, QualityGuardedStrategy strategy, MeterRegistry meters,
                                   AlternativeAnswerCollector alternatives) {
        this.snapshot = snapshot;
        this.strategy = strategy;
        this.meters = meters;
        this.alternatives = alternatives;
    }

    @Override
    public void observe(String group, List<RouteCandidate> candidates, RoutingDecision served,
                        ChatCompletionRequest request, String tenant, String taskTypeHint) {
        if (served == null || served.constraint() != null) {
            return;   // a quality-guarded decision is enforced, not observed
        }
        var loaded = snapshot.current().orElse(null);
        var profiles = loaded == null ? null : loaded.byGroup().get(group);
        if (profiles == null || profiles.isEmpty()) {
            return;
        }
        if (profiles.stream().anyMatch(p -> "jev".equals(p.taskSource()))) {
            count("skipped_jev_profile", "none");
            return;
        }
        RoutingContext ctx = RoutingContext.of(request == null ? group : request.model(), tenant,
                request == null ? null : request.messages(), taskTypeHint, group);
        String wouldServe;
        String state;
        String profile = null;
        try {
            var c = strategy.constraintFor(ctx, candidates);
            profile = c.profileId();
            List<RouteCandidate> eligible = candidates.stream().filter(x -> c.qualified().contains(x.model())).toList();
            if (c.refusal() != null) {
                wouldServe = null;
                state = "refused_" + c.refusal();
            } else if (!eligible.isEmpty()) {
                wouldServe = strategy.cheapestOf(eligible).model();
                state = "qualified";
            } else {
                wouldServe = c.baselineChain().stream()
                        .filter(m -> candidates.stream().anyMatch(x -> x.model().equals(m))).findFirst().orElse(null);
                state = wouldServe == null ? "refused_no_eligible_baseline" : "baseline";
            }
        } catch (QualityPolicyUnavailableException e) {
            wouldServe = null;
            state = "refused_" + e.reason();
        }
        String servedModel = served.candidate().model();
        count(wouldServe != null && wouldServe.equals(servedModel) ? "agree" : "disagree", state);
        synchronized (recent) {
            if (recent.size() == BUFFER) recent.removeFirst();
            recent.addLast(new Observation(Instant.now(), group, servedModel, wouldServe, state,
                    loaded.version(), profile));
        }
        if (alternatives != null && wouldServe != null && !wouldServe.equals(servedModel) && "qualified".equals(state)) {
            String would = wouldServe;
            candidates.stream().filter(x -> x.model().equals(would)).findFirst()
                    .ifPresent(target -> alternatives.maybeCollect(served.decisionId(), target, request));
        }
    }

    public List<Observation> recent() {
        synchronized (recent) {
            return new ArrayList<>(recent);
        }
    }

    private void count(String outcome, String state) {
        meters.counter("pointsman.quality.observation", "outcome", outcome, "state", state).increment();
    }
}
