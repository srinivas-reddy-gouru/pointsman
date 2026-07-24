package io.illg.gateway;

import io.illg.gateway.cache.CacheProperties;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.guardrail.rules.AllowedModelsProperties;
import io.illg.gateway.guardrail.rules.BlockedPatternProperties;
import io.illg.gateway.guardrail.rules.ContainsProperties;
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
        // GR-3 Pack 1 (all enabled:false — Ruling G-C)
        ContainsProperties.class,
        io.illg.gateway.guardrail.rules.CountRules.CharCountProperties.class,
        io.illg.gateway.guardrail.rules.CountRules.WordCountProperties.class,
        io.illg.gateway.guardrail.rules.CountRules.SentenceCountProperties.class,
        io.illg.gateway.guardrail.rules.EndsWithRule.EndsWithProperties.class,
        io.illg.gateway.guardrail.rules.CaseCheckRule.CaseCheckProperties.class,
        // GR-3 Pack 2 (all enabled:false — Ruling G-C)
        io.illg.gateway.guardrail.rules.OutputCheckRules.NotNullProperties.class,
        io.illg.gateway.guardrail.rules.OutputCheckRules.JsonKeysProperties.class,
        io.illg.gateway.guardrail.rules.OutputCheckRules.ContainsCodeProperties.class,
        io.illg.gateway.guardrail.rules.JsonSchemaRule.JsonSchemaProperties.class,
        io.illg.gateway.guardrail.rules.ValidUrlsRule.ValidUrlsProperties.class,
        // GR-3 Pack 3, the mutators (enabled:false — Ruling G-C)
        io.illg.gateway.guardrail.rules.MutatorRules.RegexReplaceProperties.class,
        io.illg.gateway.guardrail.rules.MutatorRules.AddPrefixProperties.class,
        // GR-4, the external seam (enabled:false — Ruling G-C)
        io.illg.gateway.guardrail.rules.WebhookGuardrail.WebhookProperties.class,
        io.illg.gateway.guardrail.rules.LogGuardrail.LogProperties.class,
        // GR-6 partner pack (enabled:false — Ruling G-C)
        io.illg.gateway.guardrail.rules.OpenAiModerationGuardrail.OpenAiModerationProperties.class,
        io.illg.gateway.guardrail.rules.MistralModerationGuardrail.MistralModerationProperties.class,
        io.illg.gateway.guardrail.rules.AzureContentSafetyGuardrail.AzureContentSafetyProperties.class,
        AuthProperties.class, PricingProperties.class,
        CatalogProperties.class})
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
