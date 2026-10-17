package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ThreadLocalRandom;

/**
 * The ONE cost sampler: quality profiles with {@code selection: cost} and {@code strategy: bandit} groups with
 * {@code objective: cost} share it, each under its own scope. Always present, independent of the quality and bandit
 * feature flags: it is inert until a profile or group selects it, and the controller feeds it only for such requests.
 */
@Configuration(proxyBeanMethods = false)
public class CostSamplerConfiguration {

    @Bean
    QualityCostSelector costSampler(MeterRegistry meters) {
        return new QualityCostSelector(meters, ThreadLocalRandom::current);
    }
}
