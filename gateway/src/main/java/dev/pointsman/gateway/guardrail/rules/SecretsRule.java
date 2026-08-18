package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.GuardrailText;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.SecretPatterns;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;

/**
 * Blocks requests whose prompt contains a credential (API key, AWS key, JWT, private key, …) so secrets
 * aren't forwarded to a provider and logged downstream. Reports the secret <em>type</em>, never the
 * value. See {@link SecretPatterns}.
 */
@Component
public class SecretsRule extends AbstractGuardrail {

    public SecretsRule(
            @Value("${pointsman.guardrails.rules.secrets.enabled:true}") boolean enabled,
            @Value("${pointsman.guardrails.rules.secrets.mode:enforce}") String mode) {
        super(enabled, GuardrailMode.parse(mode));
    }

    @Override public String name() { return "secrets"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 300; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        for (ChatMessage m : ctx.request().messages()) {
            Optional<String> hit = SecretPatterns.detect(GuardrailText.scannable(m));   // T-4: args too
            if (hit.isPresent()) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "detected a possible credential in the prompt (" + hit.get() + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
