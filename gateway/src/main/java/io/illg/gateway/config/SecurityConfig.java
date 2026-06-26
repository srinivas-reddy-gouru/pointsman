package io.illg.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.tenancy.AuthProperties;
import io.illg.gateway.tenancy.VirtualKeyAuthFilter;
import io.illg.gateway.tenancy.VirtualKeyAuthenticator;
import io.illg.gateway.tenancy.VirtualKeyPrincipal;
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

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           VirtualKeyAuthenticator virtualKeyAuthenticator,
                                           ObjectMapper objectMapper,
                                           AuthProperties authProperties,
                                           @Value("${illg.auth.require-virtual-key:true}") boolean requireVirtualKey)
            throws Exception {

        // Data-plane auth (/v1/**). Constructed here, not as a @Component, so it lives only inside the
        // Spring Security chain (the SecurityContext it sets survives to the controller) and is not
        // also auto-registered as a top-level servlet filter. The default principal is the shared
        // "anonymous consumer" used for keyless traffic when require-virtual-key=false.
        VirtualKeyPrincipal defaultPrincipal = VirtualKeyPrincipal.anon(authProperties.defaultKey());
        VirtualKeyAuthFilter virtualKeyAuthFilter =
                new VirtualKeyAuthFilter(virtualKeyAuthenticator, objectMapper, requireVirtualKey, defaultPrincipal);

        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // HTTP Basic for the control plane (/admin/**). The DaoAuthenticationProvider is
            // auto-wired from the AdminUserDetailsService + PasswordEncoder beans (bcrypt).
            .httpBasic(Customizer.withDefaults())
            .addFilterBefore(virtualKeyAuthFilter, UsernamePasswordAuthenticationFilter.class)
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
     * Password hashing for control-plane {@link io.illg.gateway.tenancy.User} accounts.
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
