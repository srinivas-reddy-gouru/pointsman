package io.illg.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.identity.ApiKeyAuthFilter;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityResolver;
import io.illg.gateway.tenancy.AuthProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);

    /**
     * True when keyless traffic would run with NO caps at all: {@code require-virtual-key=false} and the
     * {@code default-key} config carries no budget, no rate limits, and no model allow-list. That
     * combination is unlimited unauthenticated access to the providers and must never happen silently.
     */
    static boolean anonymousModeIsUnlimited(boolean requireVirtualKey, AuthProperties.DefaultKey config) {
        if (requireVirtualKey) {
            return false;
        }
        return config == null
                || (config.budgetUsd() == null && config.rateLimitRpm() == null
                        && config.rateLimitTpm() == null
                        && (config.allowedModels() == null || config.allowedModels().isEmpty()));
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           IdentityResolver identityResolver,
                                           ObjectMapper objectMapper,
                                           AuthProperties authProperties,
                                           // ObjectProvider: @WebMvcTest slices import THIS config without
                                           // component-scanning observability/ — absent means auth-span off.
                                           org.springframework.beans.factory.ObjectProvider<
                                                   io.illg.gateway.observability.GatewayTracing> tracing,
                                           @Value("${illg.auth.require-virtual-key:true}") boolean requireVirtualKey)
            throws Exception {

        // Data-plane auth (/v1/**): ApiKeyAuthFilter, unconditionally. Constructed here, not as a
        // @Component, so it lives only inside the Spring Security chain (the SecurityContext it sets
        // survives to the controller) and is not also auto-registered as a top-level servlet filter.
        // A missing key is 401 when require-virtual-key=true, or the shared anonymous identity when
        // false (dev / the H2 fast suite); a present-but-invalid key is ALWAYS 401.
        if (anonymousModeIsUnlimited(requireVirtualKey, authProperties.defaultKey())) {
            log.warn("require-virtual-key=false with NO default-key limits configured: every keyless "
                    + "/v1/** request runs UNLIMITED against the providers (no budget, no rate limit, "
                    + "all models). Intended only for local trials — set illg.auth.default-key.* caps "
                    + "or require-virtual-key=true before exposing this gateway.");
        }
        OncePerRequestFilter dataPlaneAuthFilter = new ApiKeyAuthFilter(
                identityResolver, objectMapper, requireVirtualKey,
                anonIdentity(authProperties.defaultKey()),
                tracing.getIfAvailable(io.illg.gateway.observability.GatewayTracing::disabled));

        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // HTTP Basic for the control plane (/admin/**). The DaoAuthenticationProvider is
            // auto-wired from the AdminUserDetailsService + PasswordEncoder beans (bcrypt).
            .httpBasic(Customizer.withDefaults())
            .addFilterBefore(dataPlaneAuthFilter, UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // Actuator health/info/prometheus — open (Prometheus scrapes these)
                .requestMatchers("/actuator/health", "/actuator/info", "/actuator/prometheus").permitAll()
                // Spring Cloud refresh + WRITABLE env (retunes the cache cosine threshold at runtime) —
                // env mutation + config exposure, so ADMIN-only over HTTP Basic. The retune flow is the
                // same, just authenticated: POST /actuator/env with admin credentials.
                .requestMatchers("/actuator/refresh", "/actuator/env", "/actuator/env/**").hasRole("ADMIN")
                // Internal diagnostics + cache admin (invalidation) — ADMIN-only, same trust domain.
                .requestMatchers("/internal/**").hasRole("ADMIN")
                // Control-plane admin API — any authenticated account can reach the URL; per-endpoint
                // @PreAuthorize annotations enforce the actual role + tenant-scope rules.
                .requestMatchers("/admin/**").hasAnyRole("ADMIN", "TENANT_ADMIN", "VIEWER")
                // Chat completions: the ApiKeyAuthFilter above resolves the key (and enforces
                // presence when illg.auth.require-virtual-key=true); authorization itself stays open.
                .requestMatchers("/v1/**").permitAll()
                // Everything else requires authentication.
                .anyRequest().authenticated()
            );

        return http.build();
    }

    /**
     * Builds the shared anonymous standalone identity for keyless {@code /v1/**} traffic when
     * {@code require-virtual-key=false} (the new-filter equivalent of {@code VirtualKeyPrincipal.anon}):
     * no parents (global scope only), active, with limits from the {@code default-key} config.
     */
    private static IdentityBundle anonIdentity(AuthProperties.DefaultKey config) {
        IdentityBundle.Limits keyLimits = config == null ? IdentityBundle.Limits.NONE
                : new IdentityBundle.Limits(config.rateLimitRpm(), config.rateLimitTpm(),
                        config.budgetUsd(), null, config.budgetReset());
        // REQ-S3-12: the anonymous scope chain is all-INHERIT — "no key" never means "no filter":
        // A* = the serviceable catalog, E(r) = its capability-filtered subset. The one exception
        // is a config-authored default-key allow-list, which is the anon "key" level's own
        // EXPLICIT policy (the same shape any key would have).
        java.util.List<String> configured = config == null ? null : config.allowedModels();
        io.illg.gateway.identity.AllowPolicy keyAllow =
                (configured == null || configured.isEmpty())
                        ? io.illg.gateway.identity.AllowPolicy.inherit()
                        : new io.illg.gateway.identity.AllowPolicy.Explicit(java.util.Set.copyOf(configured));
        return new IdentityBundle(null, true, null, null, null, keyLimits,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                null,
                io.illg.gateway.identity.AllowPolicy.inherit(),
                io.illg.gateway.identity.AllowPolicy.inherit(),
                io.illg.gateway.identity.AllowPolicy.inherit(),
                keyAllow, null, null, null, null);
    }

    /**
     * Password hashing for control-plane {@link io.illg.gateway.tenancy.AdminAccount} accounts.
     *
     * <p>Bcrypt is used (not the fast SHA-256 applied to virtual keys) precisely because admin
     * passwords are human-chosen and therefore low-entropy: bcrypt's deliberate, salted slowness
     * makes an offline crack of a stolen hash expensive. Virtual keys, being 128-bit random, gain
     * nothing from that slowness and use SHA-256 on the request hot path instead.
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
