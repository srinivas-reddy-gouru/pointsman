package dev.pointsman.gateway.config;

import dev.pointsman.gateway.proxy.UpstreamRateLimitCapture;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.boot.web.reactive.function.client.WebClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Installs {@link UpstreamRateLimitCapture} on the Boot-provided client builders, which is how
 * the three CODE-BACKED vendors' clients are built: Spring AI's {@code openAiApi} and
 * {@code anthropicApi} beans take {@code ObjectProvider<RestClient.Builder>} and
 * {@code ObjectProvider<WebClient.Builder>} (verified against the 1.1.0 autoconfiguration
 * classes), and Boot applies every customizer bean to the builders it hands out.
 *
 * <p>The row-backed providers build their own clients in {@code DynamicChatModelCache} and
 * install the same capture there explicitly - the configs.default gap, where yaml-named vendors
 * get the careful treatment and dynamic ones inherit whatever fell through, has bitten this
 * program twice, so both paths name the capture rather than one inheriting it.
 */
@Configuration
public class UpstreamRateLimitCaptureConfig {

    @Bean
    RestClientCustomizer upstreamRateLimitRestCapture() {
        return builder -> builder.requestInterceptor(UpstreamRateLimitCapture.restInterceptor());
    }

    @Bean
    WebClientCustomizer upstreamRateLimitWebCapture() {
        return builder -> builder.filter(UpstreamRateLimitCapture.webFilter());
    }
}
