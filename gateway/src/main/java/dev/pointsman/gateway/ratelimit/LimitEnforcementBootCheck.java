package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.tenancy.AuthProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Lying-control fix: refuse to start when limits are CONFIGURED and the shared counter store is
 * DISABLED.
 *
 * <p>With {@code pointsman.redis.enabled=false} the counter-store beans ({@code RedisScriptExecutor},
 * {@code RateLimitStrategyRegistry}) are absent, {@link LimitRuleEngine} yields no verdict, and the
 * request path skips admission entirely - while every configured budget and rate limit stays
 * visible on the admin surface, editable, and echoed back. The operator sets a cap, sees it, and
 * it is enforced by nothing. The shipped default is {@code true}, so this refuses only a
 * combination somebody has to opt into, and it names the setting they must change.
 *
 * <p><b>WHAT "CONFIGURED" MEANS HERE, and the honest limit of it.</b> This check reads the
 * ENGINE-GLOBAL ceilings ({@code pointsman.ratelimit.global-rpm|global-tpm|global-budget-micros|
 * global-concurrency}), because those are the only limits that are definitively readable at
 * startup: they are configuration, they are bound before any bean initialises, and they cannot
 * change afterwards without a restart.
 *
 * <p>PER-LEVEL limits (org/app/user/key rows) are deliberately NOT read here. They live in the
 * database and are created and edited at runtime through the admin API, so a boot-time count
 * would catch only the limits that happened to exist at boot and would silently miss every one
 * created afterwards - false assurance, which is the same disease this check exists to cure.
 * That half is closed by {@link dev.pointsman.gateway.identity.LimitWriteGuard}: the admin path
 * refuses a limit write while the store is disabled, so no per-level limit can come to exist
 * that this check would have missed.
 *
 * <p>The DEFAULT-KEY ceilings ({@code pointsman.auth.default-key.*}) joined the boot read for the
 * same reason the globals are here: they are configuration, definitively readable at startup,
 * and synthesized into rules that the disabled store would silently not enforce.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "false")
public class LimitEnforcementBootCheck implements InitializingBean {

    static final String SETTING = "pointsman.redis.enabled";

    private final RateLimitProperties properties;
    private final AuthProperties.DefaultKey defaultKey;

    public LimitEnforcementBootCheck(RateLimitProperties properties, AuthProperties authProperties) {
        this.properties = properties;
        this.defaultKey = authProperties.defaultKey();
    }

    @Override
    public void afterPropertiesSet() {
        List<String> configured = new ArrayList<>(4);
        addIfPositive(configured, "pointsman.ratelimit.global-rpm", properties.getGlobalRpm());
        addIfPositive(configured, "pointsman.ratelimit.global-tpm", properties.getGlobalTpm());
        addIfPositive(configured, "pointsman.ratelimit.global-budget-micros", properties.getGlobalBudgetMicros());
        addIfPositive(configured, "pointsman.ratelimit.global-concurrency", properties.getGlobalConcurrency());
        if (defaultKey != null) {
            addIfPositive(configured, "pointsman.auth.default-key.rate-limit-rpm",
                    defaultKey.rateLimitRpm() == null ? null : defaultKey.rateLimitRpm().longValue());
            addIfPositive(configured, "pointsman.auth.default-key.rate-limit-tpm",
                    defaultKey.rateLimitTpm() == null ? null : defaultKey.rateLimitTpm().longValue());
            if (defaultKey.budgetUsd() != null && defaultKey.budgetUsd().signum() > 0) {
                configured.add("pointsman.auth.default-key.budget-usd=" + defaultKey.budgetUsd().stripTrailingZeros().toPlainString());
            }
        }
        if (configured.isEmpty()) {
            return;
        }
        throw new IllegalStateException(
                "Refusing to start: rate limits are configured (" + String.join(", ", configured)
                        + ") but the shared counter store is disabled, so admission is skipped and "
                        + "those limits are enforced by nothing. Set " + SETTING + "=true to enforce "
                        + "them, or remove the limits. A configured limit that nothing enforces is a "
                        + "control that lies to the operator who set it.");
    }

    private static void addIfPositive(List<String> into, String name, Long value) {
        if (value != null && value > 0) {
            into.add(name + "=" + value);
        }
    }
}
