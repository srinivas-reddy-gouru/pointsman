package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.DecisionContext;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

/**
 * {@code pointsman.bandit.learn-from-direct} (16 Oct 2026): what a request routed to ONE concrete model - named directly,
 * or resolved to one by the key/tenant default or the cheapest-allowed rung - teaches the bandit groups that contain that
 * model.
 *
 * <ul>
 *   <li>{@code off} (default): nothing. Direct traffic is served exactly as before and no bandit hears of it.</li>
 *   <li>{@code observe}: for every {@code strategy: bandit} group of the configuration whose members include the model that
 *       served, the observation is recorded - for an {@code objective: cost} group, the call's priced usage (or its
 *       failure) enters the cost sampler's estimate for that model in the group's scope, without discounting the other
 *       members (no choice among them was made); for a {@code balanced} group, one completion or failure reward goes to
 *       the learner under the request's tenant and task-type key, for the served arm, marked {@code provenance: direct}
 *       so it can be weighted or excluded later.</li>
 * </ul>
 *
 * <p>What is learned is OPERATIONAL: cost, latency, length, whether the call returned. Never quality: a direct request gets
 * no {@code X-Decision-Id}, so no rating can attach to it, and quality-guarded profiles never see it. The reason is
 * selection bias - callers choose models for their hard prompts, so a direct model's success says as much about the
 * prompts as about the model. A served arm that is not a member of a balanced group (another provider's deployment of
 * the same model) teaches that group nothing, under either objective.
 */
@Component
public class DirectRequestLearning {

    public enum Mode { OFF, OBSERVE }

    private final Mode mode;
    private final ObjectProvider<RoutingProperties> routing;
    private final ObjectProvider<BanditParametersRegistry> parameters;
    private final ObjectProvider<RewardReporter> rewards;
    private final ObjectProvider<QualityCostSelector> costSampler;
    private final ObjectProvider<ModelRegistry> registry;
    private final MeterRegistry meters;

    public DirectRequestLearning(@Value("${pointsman.bandit.learn-from-direct:off}") String mode,
                                 ObjectProvider<RoutingProperties> routing,
                                 ObjectProvider<BanditParametersRegistry> parameters,
                                 ObjectProvider<RewardReporter> rewards,
                                 ObjectProvider<QualityCostSelector> costSampler,
                                 ObjectProvider<ModelRegistry> registry,
                                 MeterRegistry meters) {
        this.mode = parse(mode);
        this.routing = routing;
        this.parameters = parameters;
        this.rewards = rewards;
        this.costSampler = costSampler;
        this.registry = registry;
        this.meters = meters;
    }

    /** Blank = off; an unknown value refuses the boot (a typo must not silently mean the other mode). */
    static Mode parse(String value) {
        if (value == null || value.isBlank()) {
            return Mode.OFF;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "off" -> Mode.OFF;
            case "observe" -> Mode.OBSERVE;
            default -> throw new IllegalArgumentException(
                    "pointsman.bandit.learn-from-direct must be off or observe, not '" + value + "'");
        };
    }

    public boolean enabled() {
        return mode == Mode.OBSERVE;
    }

    /** The configured mode as written in configuration: off or observe. */
    public String mode() {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    /**
     * The request's terminal exit: its failed attempts, then the serving attempt's usage (served) or failure
     * ({@code servedArmFailed}).
     */
    public void observe(DirectObservationScope d, RoutingOutcome.Capture capture, ChatCompletionResponse response,
                        boolean servedUpstream, boolean servedArmFailed) {
        if (!enabled() || d == null || capture == null) {
            return;
        }
        RoutingProperties props = routing.getIfAvailable();
        if (props == null || props.groups() == null) {
            return;
        }
        RoutingOutcome served = capture.get();
        List<RoutingOutcome> failed = capture.failedAttempts();
        var sampler = costSampler.getIfAvailable();
        // R1 (review 17 Oct 2026): priced with the request's ADMITTED snapshot, the configuration it was served under;
        // the live registry only when no admitted snapshot was recorded (a caller outside the request path)
        var reg = registry.getIfAvailable();
        RegistrySnapshot prices = capture.pricingSnapshot() != null ? capture.pricingSnapshot()
                : reg == null ? null : reg.snapshot();
        TreeSet<String> balancedArms = new TreeSet<>();
        for (Map.Entry<String, RoutingProperties.ModelGroup> e : props.groups().entrySet()) {
            RoutingProperties.ModelGroup g = e.getValue();
            if (g == null || !"bandit".equals(g.strategy()) || g.candidates() == null) {
                continue;
            }
            // membership is by ARM (provider:model), as the group's own decisions are: the same model behind another
            // provider is not this group's member, and its cost or failures say nothing about the member. The member is
            // the group's own structured (provider, model) pair; the outcome's arm id is only compared with it.
            List<RouteCandidate> members = g.candidates().stream()
                    .map(c -> RouteCandidate.of(c.provider(), c.model())).toList();
            if (RoutingProperties.ModelGroup.OBJECTIVE_COST.equals(g.objectiveOrDefault())) {
                if (sampler == null || prices == null) {
                    continue;
                }
                String scope = CostObjectiveScope.scopeOf(d.tenant(), e.getKey());
                for (RoutingOutcome f : failed) {
                    RouteCandidate arm = memberOf(members, f.armId());
                    if (arm != null) {
                        sampler.failedObservedIn(scope, arm);
                    }
                }
                RouteCandidate arm = served == null ? null : memberOf(members, served.armId());
                if (arm != null) {
                    if (servedArmFailed) {
                        sampler.failedObservedIn(scope, arm);
                    } else if (servedUpstream && response != null) {
                        // without reported usage the completion still counts (reliability only, no invented cost)
                        sampler.observedIn(scope, arm, response.usage(), prices, d.promptTokens());
                    }
                }
            } else {
                members.forEach(m -> balancedArms.add(m.id()));
            }
        }
        if (balancedArms.isEmpty()) {
            return;
        }
        var reporter = rewards.getIfAvailable();
        var params = parameters.getIfAvailable();
        if (reporter == null || params == null) {
            return;
        }
        String key = params.samplingKey(d.tenant(), d.taskType());
        List<String> arms = new ArrayList<>(balancedArms);
        DecisionContext ctx = DecisionContext.of(d.taskType(), d.promptTokens());
        for (RoutingOutcome f : failed) {
            if (f.armId() != null && balancedArms.contains(f.armId())) {
                reporter.reportFailure(outcome(f.armId(), f.callStartMs(), key, arms, ctx));
                count("failure");
            }
        }
        if (served == null || served.armId() == null || !balancedArms.contains(served.armId())) {
            return;
        }
        RoutingOutcome o = outcome(served.armId(), served.callStartMs(), key, arms, ctx);
        if (servedArmFailed) {
            reporter.reportFailure(o);
            count("failure");
        } else if (servedUpstream && response != null) {
            String finish = response.choices() != null && !response.choices().isEmpty()
                    ? response.choices().get(0).finishReason() : null;
            reporter.reportAsync(o, System.currentTimeMillis() - served.callStartMs(), response.model(),
                    response.usage(), finish, null, prices);
            count("completion");
        }
    }

    /** A gateway-minted observation id: never sent to the client, so no rating can ever attach to it. */
    private static RoutingOutcome outcome(String arm, long start, String key, List<String> arms, DecisionContext ctx) {
        return new RoutingOutcome(UUID.randomUUID().toString(), start, arm, "direct", key, "direct", arms, ctx);
    }

    /** The group member whose arm id this is, or null (compared, never parsed). */
    private static RouteCandidate memberOf(List<RouteCandidate> members, String armId) {
        if (armId == null) {
            return null;
        }
        for (RouteCandidate m : members) {
            if (armId.equals(m.id())) {
                return m;
            }
        }
        return null;
    }

    private void count(String kind) {
        if (meters != null) {
            meters.counter("gateway.bandit.direct_observations", "kind", kind).increment();
        }
    }
}
