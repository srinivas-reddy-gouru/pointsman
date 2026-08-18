package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Says out loud when a model is being priced with a FALLBACK rather than a configured rate.
 *
 * <p>A cached read with no declared cache rate prices at the ordinary input rate. That is the right
 * default — it reproduces the previous arithmetic and errs by overstating, so a budget refuses
 * early rather than late — but a silent fallback is the shape this project keeps removing: a
 * number that looks computed and is a substitution.
 *
 * <h2>Two payoffs, and the second is the less obvious one</h2>
 * <p>The announcement names both, because an operator told only about billing will fix it for
 * billing and never learn the rest:
 * <ul>
 *   <li><b>Cost accuracy.</b> Cached tokens billed at full input rate overstate the bill.</li>
 *   <li><b>Routing quality.</b> With no declared rates, a model serving 90% from cache prices
 *       IDENTICALLY to one serving none — so the bandit's cost component sees no difference on
 *       exactly the traffic where the difference is largest. Declaring the rates is what gives the
 *       router a signal it currently cannot see.</li>
 * </ul>
 *
 * <h2>Observation, not boot</h2>
 * <p>Firing at startup for every model without cache rates would be noisy and mostly wrong: most
 * models never serve cached traffic, so an operator would learn to filter the channel the real
 * signal eventually arrives on. Worse, boot CANNOT KNOW — whether a model's traffic is cached
 * depends on the caller's prompts, not on configuration, so a boot warning asserts something the
 * gateway has no evidence for.
 *
 * <p>This fires on evidence: the provider reported cached tokens, the model declares no cache
 * rates, therefore this model is being mispriced right now. Once per model, state-change-loud —
 * WARN on entering the degraded state, INFO on leaving it when rates are later declared — matching
 * the bandit-blindness warning's shape rather than inventing a second one.
 */
@Component
public class CachePricingObserver {

    private static final Logger log = LoggerFactory.getLogger(CachePricingObserver.class);

    /** Models currently known to be serving cached traffic with no declared rates. */
    private final Set<String> degraded = ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> announced = new ConcurrentHashMap<>();

    public CachePricingObserver(MeterRegistry meters) {
        // A boot WARN scrolls away; a gauge is visible in a running system and can be alerted on.
        meters.gauge("pointsman.pricing.cache_rates_undeclared", degraded, Set::size);
    }

    /**
     * Called once per priced response. Cheap and allocation-free on the overwhelmingly common
     * path — no cached tokens, or rates declared — so it can sit on the request path.
     */
    public void observe(String modelId, Usage usage, RegistrySnapshot.ModelEntry entry) {
        if (modelId == null || usage == null || entry == null) {
            return;
        }
        boolean servedCached = nz(usage.cacheReadTokens()) > 0 || nz(usage.cacheWriteTokens()) > 0;
        if (!servedCached) {
            return;   // no evidence either way: say nothing
        }
        if (entry.hasDeclaredCacheRates()) {
            if (degraded.remove(modelId) && announced.remove(modelId) != null) {
                log.info("Cache rates are now declared for model '{}' - cached tokens are priced "
                        + "at their own rates again, and the router's cost signal is restored.",
                        modelId);
            }
            return;
        }
        if (degraded.add(modelId) && announced.putIfAbsent(modelId, Boolean.TRUE) == null) {
            log.warn("Model '{}' served prompt-cached tokens but declares no cache rates, so they "
                    + "are priced at the ordinary INPUT rate. Two consequences: (1) cost figures "
                    + "OVERSTATE for this model's cached traffic - the ledger, budget counters and "
                    + "the 402's remaining balance all inherit it; (2) the router is BLIND to the "
                    + "saving - with no declared rates a heavily-cached model prices identically "
                    + "to an uncached one, so the bandit's cost component cannot tell them apart. "
                    + "Declare cache_read_per_1k and cache_write_per_1k on the model row to fix "
                    + "both.", modelId);
        }
    }

    private static int nz(Integer i) {
        return i == null ? 0 : i;
    }
}
