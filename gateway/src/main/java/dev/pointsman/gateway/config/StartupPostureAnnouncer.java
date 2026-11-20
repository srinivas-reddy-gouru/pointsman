package dev.pointsman.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Startup announcements for settings whose dev-friendly value would be WRONG IN PRODUCTION AND
 * SILENT about it. Each announcement is an independent WARN naming its own property - there is
 * deliberately no "production mode" flag bundling them, because a single switch deciding many
 * behaviours is how a deployment ends up with one of them wrong and no way to see which.
 *
 * <p>Announce, not refuse: every setting here has a legitimate deployment that wants it (a
 * debugging window, a trusted-network trial, a single-instance dev stack). The settings that
 * CANNOT be right in production refuse elsewhere: the pepper and its fingerprint
 * ({@code ApiKeyFactory}, {@code PepperFingerprintGuard}), configured-but-unenforceable limits
 * ({@code LimitEnforcementBootCheck}, {@code LimitWriteGuard}), the key-environment segment
 * (compose-level {@code ${VAR:?}}).
 *
 * <p>Every line goes to the console appender, so it is legible from {@code docker logs} - the
 * deployability arc's standard for "announced".
 */
@Component
public class StartupPostureAnnouncer implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(StartupPostureAnnouncer.class);

    /** Values that make a provider credential a stand-in, not a secret. */
    static final Set<String> PLACEHOLDER_KEYS = Set.of(
            "dummy", "dummy-key", "changeme", "change-me", "placeholder", "your-key-here",
            "test-key", "xxx", "sk-xxx", "none");

    private final boolean debugSampleContent;
    private final boolean allowRequestOverride;
    private final boolean envPostEnabled;
    private final boolean counterStoreEnabled;
    private final String openaiKey;
    private final String anthropicKey;
    private final boolean debugLoggingOn;

    @Autowired
    public StartupPostureAnnouncer(
            @Value("${pointsman.cache.debug-sample-content:false}") boolean debugSampleContent,
            @Value("${pointsman.guardrails.allow-request-override:false}") boolean allowRequestOverride,
            @Value("${management.endpoint.env.post.enabled:false}") boolean envPostEnabled,
            @Value("${pointsman.redis.enabled:true}") boolean counterStoreEnabled,
            @Value("${spring.ai.openai.api-key:}") String openaiKey,
            @Value("${spring.ai.anthropic.api-key:}") String anthropicKey) {
        this(debugSampleContent, allowRequestOverride, envPostEnabled, counterStoreEnabled,
                openaiKey, anthropicKey,
                LoggerFactory.getLogger("dev.pointsman.gateway").isDebugEnabled());
    }

    StartupPostureAnnouncer(boolean debugSampleContent, boolean allowRequestOverride,
                            boolean envPostEnabled, boolean counterStoreEnabled,
                            String openaiKey, String anthropicKey, boolean debugLoggingOn) {
        this.debugSampleContent = debugSampleContent;
        this.allowRequestOverride = allowRequestOverride;
        this.envPostEnabled = envPostEnabled;
        this.counterStoreEnabled = counterStoreEnabled;
        this.openaiKey = openaiKey;
        this.anthropicKey = anthropicKey;
        this.debugLoggingOn = debugLoggingOn;
    }

    @Override
    public void afterPropertiesSet() {
        if (debugSampleContent) {
            log.warn("pointsman.cache.debug-sample-content=true - cache-hit debug samples will store "
                    + "customer PROMPT AND RESPONSE TEXT durably in cache_hit_samples. This is a "
                    + "debugging-window setting: turn it off when the window closes (the nightly "
                    + "purge bounds retention at pointsman.retention.cache-samples-days, not exposure).");
        }
        if (allowRequestOverride) {
            log.warn("pointsman.guardrails.allow-request-override=true - any caller can skip guardrail "
                    + "rules per request via the X-Guardrails header. Keep this only where every "
                    + "caller is trusted; on an open ingress it disables the safety chain.");
        }
        if (envPostEnabled) {
            log.warn("POST /actuator/env is enabled (management.endpoint.env.post.enabled=true) - "
                    + "runtime-WRITABLE configuration is exposed on the management surface. Restrict "
                    + "it to an internal interface or the admin proxy; never expose it on the "
                    + "data-plane ingress (the LiteLLM unauthenticated-actuator CVE class).");
        }
        if (!counterStoreEnabled) {
            log.warn("pointsman.redis.enabled=false - the shared counter store is off: limits can be "
                    + "neither written nor enforced, and cache invalidation and registry propagation "
                    + "are per-instance only. This is a single-instance dev posture, not a "
                    + "production one.");
        }
        announcePlaceholder("openai", "OPENAI_API_KEY", openaiKey);
        announcePlaceholder("anthropic", "ANTHROPIC_API_KEY", anthropicKey);
        if (debugLoggingOn) {
            log.warn("debug logging is on for dev.pointsman.gateway - high volume at production traffic; "
                    + "set logging.level.dev.pointsman.gateway=INFO in production.");
        }
    }

    private static void announcePlaceholder(String provider, String envVar, String key) {
        if (key != null && !key.isBlank()
                && PLACEHOLDER_KEYS.contains(key.trim().toLowerCase(Locale.ROOT))) {
            log.warn("{} looks like a PLACEHOLDER provider credential ('{}') - the gateway boots "
                    + "(a control-plane-only trial is legitimate) but every request routed to {} "
                    + "will fail at call time with an authentication error.", envVar, key, provider);
        }
    }
}
