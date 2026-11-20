package dev.pointsman.gateway.config;

import dev.pointsman.gateway.proxy.ProviderReadTimeoutRequestFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Installs {@link ProviderReadTimeoutRequestFactory} on Spring Boot's shared {@code RestClient.Builder}, from which Spring
 * AI builds the code-backed vendors' synchronous clients. Boot applies its own request factory before the customizers, so
 * this wraps the factory Boot would have used (the same builder and settings beans) and changes nothing for a send that no
 * adapter bound a timeout to.
 */
@Configuration
public class ProviderReadTimeoutConfig {

    @Bean
    ProviderReadTimeoutRequestFactory providerReadTimeoutRequestFactory(
            ObjectProvider<ClientHttpRequestFactoryBuilder<?>> builder,
            ObjectProvider<ClientHttpRequestFactorySettings> settings,
            @Value("${pointsman.providers.connect-timeout-ms:10000}") long connectTimeoutMs) {
        ClientHttpRequestFactoryBuilder<?> b = builder.getIfAvailable(ClientHttpRequestFactoryBuilder::detect);
        ClientHttpRequestFactorySettings s = settings.getIfAvailable(ClientHttpRequestFactorySettings::defaults);
        return new ProviderReadTimeoutRequestFactory(b.build(s), connectTimeoutMs);
    }

    @Bean
    RestClientCustomizer providerReadTimeoutCustomizer(ProviderReadTimeoutRequestFactory factory) {
        return restClientBuilder -> restClientBuilder.requestFactory(factory);
    }
}
