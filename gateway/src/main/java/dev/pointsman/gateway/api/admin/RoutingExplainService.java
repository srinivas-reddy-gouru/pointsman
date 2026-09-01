package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CandidateResolver;
import dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup;
import dev.pointsman.gateway.routing.FallbackLadder;
import dev.pointsman.gateway.routing.PipelineContext;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code GET /admin/routing/explain} — the version of the ladder what-if that cannot lie: the
 * rungs come from {@link FallbackLadder#explainRungs}, which shares the live walk's own private
 * derivation, and every entry carries the LIVE breaker and cooldown reads the walk itself makes.
 * A {@code down} hypothesis is applied as an overlay on the composed {@code standing} verdict —
 * nothing real changes, no provider is called, no breaker moves.
 *
 * <h2>What it evaluates, disclosed on the wire</h2>
 * {@code view: "serviceable"} — the anonymous all-INHERIT allow set, the same reading the
 * {@code /v1/models} catalog serves a cookie-only console session. A specific key's effective
 * set may be narrower; explaining FOR a pasted key is the designed next step, not this one.
 *
 * <h2>The composed verdict</h2>
 * {@code standing} = breaker not OPEN/FORCED_OPEN, not on cooldown, and not in the hypothesis —
 * exactly the walk's {@code healthy()} composition plus the overlay. {@code reaches_rung} is the
 * first allowed rung with a standing entry; rungs the configuration forbids (tier up/down off)
 * ride the wire with {@code allowed: false} — listed and marked, never hidden.
 */
@Service
public class RoutingExplainService {

    private final ModelRegistry registry;
    private final EffectiveAllowSetCalculator calculator;
    private final CandidateResolver candidateResolver;
    private final FallbackLadder ladder;

    public RoutingExplainService(ModelRegistry registry, EffectiveAllowSetCalculator calculator,
                                 CandidateResolver candidateResolver, FallbackLadder ladder) {
        this.registry = registry;
        this.calculator = calculator;
        this.candidateResolver = candidateResolver;
        this.ladder = ladder;
    }

    public ExplainResponse explain(String modelId, Set<String> downProviders) {
        RegistrySnapshot snapshot = registry.snapshot();
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(modelId);
        if (entry == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Model '" + modelId + "' has no registry record - the ladder never walks for it");
        }
        EffectiveAllowSet allowSet = calculator.compute(
                IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE), snapshot);
        PipelineContext pipeline = new PipelineContext(snapshot, allowSet, Requirements.none(), null);

        RouteCandidate primary = RouteCandidate.of(entry.provider(), modelId);
        ResolvedGroup group = candidateResolver.resolve(modelId)
                .orElseGet(() -> new ResolvedGroup("model:" + modelId, List.of(primary),
                        null, null, null));

        List<ExplainRung> rungs = new ArrayList<>();
        String reaches = null;
        for (FallbackLadder.ExplainRung r : ladder.explainRungs(primary, group, pipeline)) {
            List<ExplainEntry> entries = r.candidates().stream()
                    .map(c -> explainEntry(c, downProviders))
                    .toList();
            String label = r.rung() == 15 ? "1.5" : String.valueOf(r.rung());
            if (reaches == null && r.allowed() && entries.stream().anyMatch(ExplainEntry::standing)) {
                reaches = label;
            }
            rungs.add(new ExplainRung(label, rungName(r.rung()), r.allowed(), entries));
        }
        return new ExplainResponse(modelId, "serviceable",
                List.copyOf(downProviders).stream().sorted().toList(),
                reaches, reaches == null, rungs);
    }

    private ExplainEntry explainEntry(RouteCandidate c, Set<String> down) {
        CircuitBreaker.State breaker = ladder.breakerState(c.providerName());
        boolean breakerHealthy = breaker != CircuitBreaker.State.OPEN
                && breaker != CircuitBreaker.State.FORCED_OPEN;
        boolean cooling = ladder.onCooldown(c.id());
        boolean hypotheticallyDown = down.contains(c.providerName());
        return new ExplainEntry(c.providerName(), c.model(), c.id(), breaker.name(), cooling,
                hypotheticallyDown, breakerHealthy && !cooling && !hypotheticallyDown);
    }

    private static String rungName(int rung) {
        return switch (rung) {
            case 1 -> "the same model, elsewhere";
            case 15 -> "the chain you declared";
            case 2 -> "the same family";
            case 3 -> "the same tier";
            case 4 -> "one tier up";
            case 5 -> "one tier down";
            default -> "rung " + rung;
        };
    }

    // ── wire shape ───────────────────────────────────────────────────────────────────

    public record ExplainResponse(
            String model,
            String view,                                     // "serviceable" - the basis, disclosed
            @JsonProperty("down_hypothesis") List<String> downHypothesis,
            @JsonProperty("reaches_rung") String reachesRung, // null = exhausted
            boolean exhausted,
            List<ExplainRung> rungs) { }

    public record ExplainRung(
            String label,                                    // "1" | "1.5" | "2" | "3" | "4" | "5"
            String name,
            boolean allowed,                                 // tier rung forbidden by config → false
            List<ExplainEntry> entries) { }

    public record ExplainEntry(
            String provider,
            String model,
            String deployment,
            String breaker,                                  // the live R4j state name
            @JsonProperty("on_cooldown") boolean onCooldown,
            @JsonProperty("hypothetically_down") boolean hypotheticallyDown,
            boolean standing) { }
}
