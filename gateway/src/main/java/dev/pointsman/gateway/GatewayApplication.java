package dev.pointsman.gateway;

import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.guardrail.rules.BlockedPatternProperties;
import dev.pointsman.gateway.guardrail.rules.ContainsProperties;
import dev.pointsman.gateway.guardrail.rules.PiiProperties;
import dev.pointsman.gateway.guardrail.rules.ResponseBlockedPatternProperties;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiProperties;
import dev.pointsman.gateway.tenancy.AuthProperties;
import dev.pointsman.gateway.tenancy.PricingProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableAsync
@EnableScheduling
@EnableConfigurationProperties({dev.pointsman.gateway.routing.bandit.RewardProperties.class,
        dev.pointsman.gateway.routing.bandit.RewardCompositionProperties.class,
        dev.pointsman.gateway.routing.bandit.ExplorationProperties.class,
        ProviderProperties.class, RoutingProperties.class,
        ModelAliasProperties.class, CacheProperties.class,
        BlockedPatternProperties.class, PiiProperties.class, ResponsePiiProperties.class,
        ResponseBlockedPatternProperties.class,
        // GR-3 Pack 1 (all enabled:false — Ruling G-C)
        ContainsProperties.class,
        dev.pointsman.gateway.guardrail.rules.CountRules.CharCountProperties.class,
        dev.pointsman.gateway.guardrail.rules.CountRules.WordCountProperties.class,
        dev.pointsman.gateway.guardrail.rules.CountRules.SentenceCountProperties.class,
        dev.pointsman.gateway.guardrail.rules.EndsWithRule.EndsWithProperties.class,
        dev.pointsman.gateway.guardrail.rules.CaseCheckRule.CaseCheckProperties.class,
        // GR-3 Pack 2 (all enabled:false — Ruling G-C)
        dev.pointsman.gateway.guardrail.rules.OutputCheckRules.NotNullProperties.class,
        dev.pointsman.gateway.guardrail.rules.OutputCheckRules.JsonKeysProperties.class,
        dev.pointsman.gateway.guardrail.rules.OutputCheckRules.ContainsCodeProperties.class,
        dev.pointsman.gateway.guardrail.rules.JsonSchemaRule.JsonSchemaProperties.class,
        dev.pointsman.gateway.guardrail.rules.ValidUrlsRule.ValidUrlsProperties.class,
        // GR-3 Pack 3, the mutators (enabled:false — Ruling G-C)
        dev.pointsman.gateway.guardrail.rules.MutatorRules.RegexReplaceProperties.class,
        dev.pointsman.gateway.guardrail.rules.MutatorRules.AddPrefixProperties.class,
        // GR-4, the external seam (enabled:false — Ruling G-C)
        dev.pointsman.gateway.guardrail.rules.WebhookGuardrail.WebhookProperties.class,
        dev.pointsman.gateway.guardrail.rules.LogGuardrail.LogProperties.class,
        // GR-6 partner pack (enabled:false — Ruling G-C)
        dev.pointsman.gateway.guardrail.rules.OpenAiModerationGuardrail.OpenAiModerationProperties.class,
        dev.pointsman.gateway.guardrail.rules.MistralModerationGuardrail.MistralModerationProperties.class,
        dev.pointsman.gateway.guardrail.rules.AzureContentSafetyGuardrail.AzureContentSafetyProperties.class,
        AuthProperties.class, PricingProperties.class,
        CatalogProperties.class})
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
