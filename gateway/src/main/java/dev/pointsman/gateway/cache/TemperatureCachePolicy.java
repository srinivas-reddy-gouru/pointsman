package dev.pointsman.gateway.cache;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Resolves the effective {@link TemperatureMode} and the per-request caching decisions that depend on
 * it. Like {@link CacheThresholds}, the global default is read from the {@link Environment} on every
 * call so it can be retuned <strong>at runtime without a restart</strong> (a dashboard/UI can
 * {@code POST /actuator/env} {@code pointsman.cache.temperature-mode}). A per-request override (the
 * {@code X-Cache-Temperature-Mode} header) always wins over the global default.
 *
 * <h2>Default (backward compatible)</h2>
 * <p>When {@code pointsman.cache.temperature-mode} is unset, the default is derived from the legacy
 * {@code pointsman.cache.allow-nondeterministic-semantic} flag: {@code true → FULL}, else {@code EXACT_ONLY}.
 * So existing deployments behave exactly as before until they opt into a mode.
 *
 * <pre>
 * # switch a running instance to GPTCache-style probabilistic caching, no restart:
 * curl -X POST localhost:8080/actuator/env \
 *   -H 'Content-Type: application/json' \
 *   -d '{"name":"pointsman.cache.temperature-mode","value":"probabilistic"}'
 * </pre>
 */
@Component
public class TemperatureCachePolicy {

    /** GPTCache forces a cache skip at/above this temperature (and the OpenAI API caps temperature at 2). */
    static final double MAX_TEMPERATURE = 2.0;

    private final Environment env;
    private final CacheProperties props;
    /** Source of U[0,1) draws for the probabilistic skip; injectable so tests are deterministic. */
    private final DoubleSupplier random;

    @Autowired
    public TemperatureCachePolicy(Environment env, CacheProperties props) {
        this(env, props, () -> ThreadLocalRandom.current().nextDouble());
    }

    TemperatureCachePolicy(Environment env, CacheProperties props, DoubleSupplier random) {
        this.env = env;
        this.props = props;
        this.random = random;
    }

    /** The mode for this request: the per-request override if present, else the live global default. */
    public TemperatureMode effectiveMode(TemperatureMode requestOverride) {
        if (requestOverride != null) {
            return requestOverride;
        }
        TemperatureMode configured = TemperatureMode.parse(env.getProperty("pointsman.cache.temperature-mode"));
        if (configured != null) {
            return configured;
        }
        return props.allowNondeterministicSemantic() ? TemperatureMode.FULL : TemperatureMode.EXACT_ONLY;
    }

    /**
     * Whether the semantic (L2) layer may be read/written for this temperature under {@code mode}.
     * Deterministic requests ({@code temperature <= 0}; an ABSENT temperature is NOT deterministic,
     * ruling R4) are always eligible; otherwise
     * only {@link TemperatureMode#FULL} and {@link TemperatureMode#PROBABILISTIC} allow L2 (so a
     * paraphrase can match), while {@link TemperatureMode#EXACT_ONLY} restricts non-deterministic
     * requests to the exact L1 layer.
     */
    public boolean semanticEligibleForTemperature(TemperatureMode mode, Double temperature) {
        if (isDeterministic(temperature)) {
            return true;
        }
        return mode == TemperatureMode.FULL || mode == TemperatureMode.PROBABILISTIC;
    }

    /**
     * Whether concurrent identical misses may be coalesced by single-flight for this temperature.
     * Deterministic requests always coalesce (they'd share the same answer anyway); for
     * {@code temperature > 0} only {@link TemperatureMode#FULL} coalesces — {@code PROBABILISTIC}
     * must not, so each non-skipped caller can still get its own sample, and {@code EXACT_ONLY}
     * leaves non-deterministic calls independent.
     */
    public boolean coalesceEligibleForTemperature(TemperatureMode mode, Double temperature) {
        return isDeterministic(temperature) || mode == TemperatureMode.FULL;
    }

    /**
     * Whether this read should randomly bypass the cache (only in {@link TemperatureMode#PROBABILISTIC}).
     * Draws once against {@link #skipProbability(double)}.
     */
    public boolean shouldSkipRead(TemperatureMode mode, Double temperature) {
        if (mode != TemperatureMode.PROBABILISTIC) {
            return false;
        }
        if (temperature == null) {
            temperature = PROVIDER_DEFAULT_TEMPERATURE;   // R4: absent samples at the provider's default
        }
        double p = skipProbability(temperature);
        return p > 0.0 && random.getAsDouble() < p;
    }

    /**
     * GPTCache's temperature→skip probability. Derived from {@code softmax([0, 1] / t)} over the
     * choice {@code [skip, don't-skip]}: {@code P(skip) = 1 / (1 + e^(1/t))}. Monotonically increasing
     * in {@code t}: {@code 0} at {@code t <= 0}, ~0.22 at 0.8, ~0.27 at 1.0, forced to {@code 1.0} at
     * {@code t >= 2}. See {@code docs/project/research/semantic-cache-audit.md}.
     */
    public static double skipProbability(double temperature) {
        if (temperature <= 0.0) {
            return 0.0;
        }
        if (temperature >= MAX_TEMPERATURE) {
            return 1.0;
        }
        return 1.0 / (1.0 + Math.exp(1.0 / temperature));
    }

    /** What a provider samples at when the request names no temperature (OpenAI's default). An
     *  ABSENT temperature is a sampled request, not a deterministic one (ruling R4, September
     *  2026 review): until this slice it was treated as 0.0 and cached as deterministic. */
    static final double PROVIDER_DEFAULT_TEMPERATURE = 1.0;

    private static boolean isDeterministic(Double temperature) {
        return temperature != null && temperature <= 0.0;
    }
}
