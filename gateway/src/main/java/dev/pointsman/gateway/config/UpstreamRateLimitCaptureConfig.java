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

    /** Phase B: the dispatch id on every code-backed provider send (Spring AI 1.1.8's openAiApi, anthropicApi and
     *  ollamaApi all take these builders). It writes nothing unless the router carried an id, so the other
     *  users of these builders, such as the policy client, send no header. */
    @Bean
    RestClientCustomizer dispatchHeaderRestCarrier() {
        return builder -> builder.requestInterceptor(dev.pointsman.gateway.proxy.DispatchHeader.restInterceptor());
    }

    @Bean
    WebClientCustomizer dispatchHeaderWebCarrier() {
        return builder -> builder.filter(dev.pointsman.gateway.proxy.DispatchHeader.webFilter());
    }
}
