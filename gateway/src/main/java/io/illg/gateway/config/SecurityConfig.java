package io.illg.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.identity.ApiKeyAuthFilter;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityResolver;
import io.illg.gateway.tenancy.AuthProperties;
import io.illg.gateway.tenancy.VirtualKeyAuthFilter;
import io.illg.gateway.tenancy.VirtualKeyAuthenticator;
import io.illg.gateway.tenancy.VirtualKeyPrincipal;
import org.springframework.beans.factory.ObjectProvider;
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

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           VirtualKeyAuthenticator virtualKeyAuthenticator,
                                           ObjectProvider<IdentityResolver> identityResolver,
                                           ObjectMapper objectMapper,
                                           AuthProperties authProperties,
                                           @Value("${illg.auth.require-virtual-key:true}") boolean requireVirtualKey,
                                           @Value("${illg.auth.identity-resolver-enabled:false}") boolean useIdentityResolver)
            throws Exception {

        // Data-plane auth (/v1/**). Constructed here, not as a @Component, so it lives only inside the
        // Spring Security chain (the SecurityContext it sets survives to the controller) and is not also
        // auto-registered as a top-level servlet filter.
        //
        // FLAG-GATED CUTOVER — illg.auth.identity-resolver-enabled (default FALSE) selects the auth path:
        //   false → the legacy VirtualKeyAuthFilter, UNCHANGED. The live controller still reads
        //           VirtualKeyPrincipal and the 900+ tests stay green — nothing about the default path moves.
        //   true  → the new ApiKeyAuthFilter (IdentityResolver bundle). Flipped at the step-5 cutover,
        //           together with the controller + rate-limiter switch to ApiKeyAuthentication.
        // IdentityResolver via ObjectProvider so the filterChain bean does not hard-require it: @WebMvcTest
        // slices that @Import(SecurityConfig) but don't load the resolver @Component still build the chain
        // (flag off → getObject() is never called). It's only resolved when the new path is enabled.
        OncePerRequestFilter dataPlaneAuthFilter;
        if (useIdentityResolver) {
            dataPlaneAuthFilter = new ApiKeyAuthFilter(
                    identityResolver.getObject(), objectMapper, requireVirtualKey,
                    anonIdentity(authProperties.defaultKey()));
        } else {
            VirtualKeyPrincipal defaultPrincipal = VirtualKeyPrincipal.anon(authProperties.defaultKey());
            dataPlaneAuthFilter = new VirtualKeyAuthFilter(
                    virtualKeyAuthenticator, objectMapper, requireVirtualKey, defaultPrincipal);
        }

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
                // Spring Cloud refresh + writable env — used to retune the cache cosine threshold
                // at runtime (no restart). Open for now; MUST be restricted to a private network /
                // authenticated before production (env mutation + config exposure).
                .requestMatchers("/actuator/refresh", "/actuator/env", "/actuator/env/**").permitAll()
                // Internal diagnostics + cache admin (invalidation) — open for now; restrict in prod
                .requestMatchers("/internal/**").permitAll()
                // Control-plane admin API — any authenticated account can reach the URL; per-endpoint
                // @PreAuthorize annotations enforce the actual role + tenant-scope rules.
                .requestMatchers("/admin/**").hasAnyRole("ADMIN", "TENANT_ADMIN", "VIEWER")
                // Chat completions: the VirtualKeyAuthFilter above resolves the key (and enforces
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
        return new IdentityBundle(null, true, null, null, null, keyLimits,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                null, config == null ? null : config.allowedModels());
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
