package io.illg.gateway;

import io.illg.gateway.cache.CacheProperties;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.guardrail.rules.AllowedModelsProperties;
import io.illg.gateway.guardrail.rules.BlockedPatternProperties;
import io.illg.gateway.guardrail.rules.PiiProperties;
import io.illg.gateway.guardrail.rules.ResponseBlockedPatternProperties;
import io.illg.gateway.guardrail.rules.ResponsePiiProperties;
import io.illg.gateway.tenancy.AuthProperties;
import io.illg.gateway.tenancy.PricingProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableAsync
@EnableScheduling
@EnableConfigurationProperties({io.illg.gateway.routing.bandit.RewardProperties.class,
        io.illg.gateway.routing.bandit.ExplorationProperties.class,
        ProviderProperties.class, RoutingProperties.class,
        ModelAliasProperties.class, CacheProperties.class,
        BlockedPatternProperties.class, PiiProperties.class, ResponsePiiProperties.class,
        AllowedModelsProperties.class, ResponseBlockedPatternProperties.class,
        AuthProperties.class, PricingProperties.class,
        CatalogProperties.class})
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
