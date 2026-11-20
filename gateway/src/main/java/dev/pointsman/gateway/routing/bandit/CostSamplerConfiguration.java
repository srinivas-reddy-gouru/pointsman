package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ThreadLocalRandom;

/**
 * The ONE cost sampler: quality profiles with {@code selection: cost} and {@code strategy: bandit} groups with
 * {@code objective: cost} share it, each under its own scope. Always present, independent of the quality and bandit
 * feature flags: it is inert until a profile or group selects it, and the controller feeds it only for such requests.
 * Its state is bounded by the three capacities below (review 17 Oct 2026, R2; the defaults are
 * {@link QualityCostSelector#DEFAULT_MAX_SCOPES} and its siblings); see {@link QualityCostSelector}.
 */
@Configuration(proxyBeanMethods = false)
public class CostSamplerConfiguration {

    @Bean
    QualityCostSelector costSampler(MeterRegistry meters,
                                    @Value("${pointsman.cost-sampler.max-scopes:10000}")
                                    int maxScopes,
                                    @Value("${pointsman.cost-sampler.max-arms-per-scope:64}")
                                    int maxArmsPerScope,
                                    @Value("${pointsman.cost-sampler.max-label-scopes:100000}")
                                    int maxLabelScopes) {
        return new QualityCostSelector(meters, ThreadLocalRandom::current, maxScopes, maxArmsPerScope, maxLabelScopes);
    }
}
