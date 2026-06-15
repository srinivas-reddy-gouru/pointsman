package io.illg.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // Actuator health/info/prometheus — open (Prometheus scrapes these)
                .requestMatchers("/actuator/health", "/actuator/info", "/actuator/prometheus").permitAll()
                // Spring Cloud refresh + writable env — used to retune the cache cosine threshold
                // at runtime (no restart). Open for now; MUST be restricted to a private network /
                // authenticated before production (env mutation + config exposure).
                .requestMatchers("/actuator/refresh", "/actuator/env", "/actuator/env/**").permitAll()
                // Internal diagnostics + cache admin (invalidation) — open for now; restrict in prod
                .requestMatchers("/internal/**").permitAll()
                // Chat completions and other LLM endpoints — open until Week 7 VirtualKeyAuthFilter
                .requestMatchers("/v1/**").permitAll()
                // Everything else requires a valid virtual key (Week 7: VirtualKeyAuthFilter)
                .anyRequest().authenticated()
            );

        return http.build();
    }
}
