package io.illg.gateway.tenancy;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.math.BigDecimal;
import java.util.List;

/**
 * Authentication configuration for the control plane and the no-auth default identity.
 *
 * <pre>
 * illg:
 *   auth:
 *     bootstrap:
 *       username: ${ILLG_ADMIN_USERNAME:}
 *       password: ${ILLG_ADMIN_PASSWORD:}
 *     default-key:                 # the "anonymous consumer" used when auth is off
 *       budget-usd: 200
 *       budget-reset: MONTHLY
 *       rate-limit-rpm: 600
 *       allowed-models: []
 * </pre>
 *
 * <p>The {@code bootstrap} block seeds the first admin (see {@link BootstrapAdminSeeder}). The
 * {@code default-key} block defines the limits applied to <em>keyless</em> traffic when
 * {@code require-virtual-key=false}: rather than special-casing "no identity", the gateway treats every
 * unauthenticated request as one shared {@link VirtualKeyPrincipal#anon default key} (the Kong
 * anonymous-consumer pattern), so all the per-key machinery — budget, rate limits, model allow-list,
 * and usage recording — applies uniformly.
 */
@ConfigurationProperties(prefix = "illg.auth")
public record AuthProperties(Bootstrap bootstrap, DefaultKey defaultKey) {

    @ConstructorBinding
    public AuthProperties {
        if (bootstrap == null) {
            bootstrap = new Bootstrap(null, null);
        }
    }

    /** Convenience constructor for callers/tests that don't configure the default key. */
    public AuthProperties(Bootstrap bootstrap) {
        this(bootstrap, null);
    }

    /** The first-run admin credential. Both fields blank ⇒ no bootstrap account is seeded. */
    public record Bootstrap(String username, String password) {

        /** True only when both a username and a password are supplied. */
        public boolean isConfigured() {
            return username != null && !username.isBlank()
                    && password != null && !password.isBlank();
        }
    }

    /**
     * The scope of the shared default key used in no-auth mode. Any field may be {@code null} (= no
     * limit), so an unconfigured default key is an unrestricted-but-recorded anonymous identity.
     */
    public record DefaultKey(
            BigDecimal budgetUsd,
            BudgetReset budgetReset,
            Integer rateLimitRpm,
            Integer rateLimitTpm,
            List<String> allowedModels
    ) {}
}
