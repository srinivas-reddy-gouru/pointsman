package dev.pointsman.gateway.ratelimit;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The MEMORY of model-keyed rule refusals - the eligibility half the two-moment gate was
 * missing. The gate (moment two) knows an arm is over its rule only AFTER the strategy picked
 * it; without memory the next request re-picks the same decisively-preferred arm and pays the
 * same elimination, every request, for as long as the rule binds (the posterior correctly never
 * moves - a {@code ModelRuleLimited} is capacity, not quality - so nothing in the reward channel
 * can ever stop the re-picking; only eligibility can).
 *
 * <p><b>Why this is not the CooldownCache.</b> The 429 cooldown is GLOBAL per deployment because
 * a provider 429 is global truth - the vendor limits everyone. A model-keyed rule is SCOPE-LOCAL
 * and possibly session-composite: cooling the deployment would exclude the model for tenants
 * whose scopes never wrote the rule. So entries here key on the refusal's own coordinates -
 * {@code scopeToken|model} plus the session exactly when the refusing counter's identity
 * mentions SESSION - and expire on the rule's own clock (the reserve script's derived
 * time-to-room), never a second arbitrary number.
 *
 * <p><b>Advisory, fail-open, never enforcement.</b> The engine WRITES entries at moment two
 * (where rule knowledge lives); the pre-strategy narrowing only READS them - plain map lookups,
 * no rules engine, no Redis. A stale entry costs one skipped probe until it expires (bounded by
 * the operator cap); a missing entry costs one wasted pick; {@code reserve()} remains the sole
 * enforcement point either way. This is what reconciles the narrowing with the ruling against a
 * rules-aware route filter: the filter never consults rules, only remembered verdicts.
 */
public final class ModelRuleRefusalMemory {

    /** Backstop against unbounded growth from high-cardinality session keys: past this size a
     *  write first sweeps expired entries (writes happen at refusals - already the slow path). */
    private static final int SWEEP_THRESHOLD = 10_000;

    private final ConcurrentHashMap<String, Long> expiries = new ConcurrentHashMap<>();
    private final Clock clock;

    public ModelRuleRefusalMemory(Clock clock) {
        this.clock = clock;
    }

    /** The advisory key: the refusing counter's resolved scope token (its own count_by SCOPE
     *  value when it counts by scope, else the refused request's leaf scope), the arm's model,
     *  and the session ONLY when the refusing counter's identity mentions SESSION - so a
     *  scope-wide rule writes one session-less entry instead of one per session. */
    public static String key(String scopeToken, String model, String sessionId) {
        return sessionId == null
                ? scopeToken + "|" + model
                : scopeToken + "|" + model + "|" + sessionId;
    }

    /** Remembers a refusal until {@code ttlMillis} from now - the refusal's derived
     *  time-to-room (capped by the operator staleness bound at the caller). Non-positive TTLs
     *  are ignored. Concurrent writes keep the LATER expiry. */
    public void record(String key, long ttlMillis) {
        if (ttlMillis <= 0) {
            return;
        }
        if (expiries.size() > SWEEP_THRESHOLD) {
            sweep();
        }
        expiries.merge(key, clock.millis() + ttlMillis, Math::max);
    }

    /** True while the refusal is still within its time-to-room. Expired entries are removed
     *  lazily here - the probe path stays a single map read. */
    public boolean blocked(String key) {
        Long until = expiries.get(key);
        if (until == null) {
            return false;
        }
        if (clock.millis() >= until) {
            expiries.remove(key, until);
            return false;
        }
        return true;
    }

    private void sweep() {
        long now = clock.millis();
        expiries.values().removeIf(expiry -> expiry <= now);
    }
}
