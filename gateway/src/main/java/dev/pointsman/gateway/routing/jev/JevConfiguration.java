package dev.pointsman.gateway.routing.jev;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Off creates neither a strategy nor a network client; the registry retains normal fallback. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "pointsman.jev", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(JevProperties.class)
public class JevConfiguration {
    @Bean(destroyMethod = "close") JevTransport jevTransport(JevProperties properties) {
        return new JevHttpTransport(properties);
    }
    @Bean JevClassifier jevClassifier(JevProperties properties, JevTransport transport, ObjectMapper mapper, MeterRegistry meters) {
        return new JevClassifier(properties, transport, mapper, meters);
    }
    @Bean JevStrategy jevStrategy(JevProperties properties, JevClassifier classifier, MeterRegistry meters) {
        return new JevStrategy(properties, classifier, meters);
    }
}
