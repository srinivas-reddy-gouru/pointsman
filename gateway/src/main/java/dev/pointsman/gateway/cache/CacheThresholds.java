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

    /** Live cosine threshold for {@code modality}: the Environment override if set, else the bound default. */
    public double thresholdFor(Modality modality) {
        Double override = env.getProperty(
                "pointsman.cache.modalities." + modality.token() + ".threshold", Double.class);
        return override != null ? override : props.thresholdFor(modality);
    }
}
