package io.illg.gateway.guardrail.rules;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import io.illg.gateway.guardrail.detect.SecretPatterns;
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
            @Value("${illg.guardrails.rules.secrets.enabled:true}") boolean enabled,
            @Value("${illg.guardrails.rules.secrets.mode:enforce}") String mode) {
        super(enabled, GuardrailMode.parse(mode));
    }

    @Override public String name() { return "secrets"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 300; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        for (ChatMessage m : ctx.request().messages()) {
            Optional<String> hit = SecretPatterns.detect(m.content());
            if (hit.isPresent()) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "detected a possible credential in the prompt (" + hit.get() + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
