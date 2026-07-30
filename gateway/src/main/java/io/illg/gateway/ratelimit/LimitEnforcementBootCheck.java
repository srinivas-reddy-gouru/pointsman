package io.illg.gateway.ratelimit;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Lying-control fix: refuse to start when limits are CONFIGURED and the shared counter store is
 * DISABLED.
 *
 * <p>With {@code illg.redis.enabled=false} the {@link RateLimitGateway} bean is absent and the
 * request path skips admission entirely - while every configured budget and rate limit stays
 * visible on the admin surface, editable, and echoed back. The operator sets a cap, sees it, and
 * it is enforced by nothing. The shipped default is {@code true}, so this refuses only a
 * combination somebody has to opt into, and it names the setting they must change.
 *
 * <p><b>WHAT "CONFIGURED" MEANS HERE, and the honest limit of it.</b> This check reads the
 * ENGINE-GLOBAL ceilings ({@code illg.ratelimit.global-rpm|global-tpm|global-budget-micros|
 * global-concurrency}), because those are the only limits that are definitively readable at
 * startup: they are configuration, they are bound before any bean initialises, and they cannot
 * change afterwards without a restart.
 *
 * <p>PER-LEVEL limits (org/app/user/key rows) are deliberately NOT read here. They live in the
 * database and are created and edited at runtime through the admin API, so a boot-time count
 * would catch only the limits that happened to exist at boot and would silently miss every one
 * created afterwards - false assurance, which is the same disease this check exists to cure.
 * Closing that half honestly needs a WRITE-time refusal on the admin path (a limit write while
 * the store is disabled), which is a separate fix on a separate surface.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "false")
public class LimitEnforcementBootCheck implements InitializingBean {

    static final String SETTING = "illg.redis.enabled";

    private final RateLimitProperties properties;

    public LimitEnforcementBootCheck(RateLimitProperties properties) {
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> configured = new ArrayList<>(4);
        addIfPositive(configured, "illg.ratelimit.global-rpm", properties.getGlobalRpm());
        addIfPositive(configured, "illg.ratelimit.global-tpm", properties.getGlobalTpm());
        addIfPositive(configured, "illg.ratelimit.global-budget-micros", properties.getGlobalBudgetMicros());
        addIfPositive(configured, "illg.ratelimit.global-concurrency", properties.getGlobalConcurrency());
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
