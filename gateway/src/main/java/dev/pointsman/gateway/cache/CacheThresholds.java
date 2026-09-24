package dev.pointsman.gateway.cache;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Resolves the live L2 cosine match threshold per modality, read from the {@link Environment} on
 * every call so it can be retuned <strong>at runtime without a restart</strong>.
 *
 * <h2>Why the Environment and not {@link CacheProperties} directly</h2>
 * <p>{@code CacheProperties} is a constructor-bound {@code record} (final, immutable), which Spring
 * Cloud's refresh machinery cannot rebind in place or CGLIB-proxy with {@code @RefreshScope}. Reading
 * {@code pointsman.cache.modalities.{modality}.threshold} straight from the live {@code Environment}
 * sidesteps that: Spring Cloud Context's <em>writable</em> {@code POST /actuator/env} (and
 * {@code POST /actuator/refresh}) mutate that Environment, so the next lookup immediately sees the
 * new value. Falls back to the bound {@code CacheProperties} default when no override is set.
 *
 * <pre>
 * # raise the threshold to 0.95 on a running instance, no restart:
 * curl -X POST localhost:8080/actuator/env \
 *   -H 'Content-Type: application/json' \
 *   -d '{"name":"pointsman.cache.modalities.text.threshold","value":"0.95"}'
 * </pre>
 */
@Component
public class CacheThresholds {

    private final Environment env;
    private final CacheProperties props;

    public CacheThresholds(Environment env, CacheProperties props) {
        this.env = env;
        this.props = props;
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CacheThresholds.class);
    /** Each rejected live value is announced once, not on every lookup. */
    private final java.util.Set<String> announcedRejections = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Live cosine threshold for {@code modality}: the Environment value if it is a number in (0, 1], else the bound
     * value. A live value outside that range is REJECTED, not used: above 1 no match can ever reach it (the semantic
     * tier silently switches off) and at or below 0 every lookup matches (another prompt's answer is served). A
     * non-number no longer throws on the request path. The rejection is announced by name (v1 qualification Q01.02,
     * 24 September 2026); startup-bound values are refused at binding by {@link CacheProperties.ModalityConfig}.
     */
    public double thresholdFor(Modality modality) {
        String key = "pointsman.cache.modalities." + modality.token() + ".threshold";
        String raw = env.getProperty(key);
        if (raw == null) {
            return props.thresholdFor(modality);
        }
        double value;
        try {
            value = Double.parseDouble(raw.trim());
        } catch (NumberFormatException notANumber) {
            return rejected(key, raw, modality);
        }
        return value > 0 && value <= 1 ? value : rejected(key, raw, modality);
    }

    private double rejected(String key, String raw, Modality modality) {
        double bound = props.thresholdFor(modality);
        if (announcedRejections.add(key + "=" + raw)) {
            log.warn("Ignoring live {}='{}': it must be a number in (0, 1]; the bound value {} stays in force",
                    key, raw, bound);
        }
        return bound;
    }
}
