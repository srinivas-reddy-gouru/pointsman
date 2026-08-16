package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * GR-3 Pack 2 — {@code json-schema}: fires when the response content (fence-aware — a model that
 * answers with JSON inside a ```json fence is answering with JSON, the Portkey behavior) is not
 * valid JSON or does not validate against the operator-configured schema.
 *
 * <p>Validator: <b>networknt json-schema-validator</b> (the Phase-0 library choice — the
 * established Jackson-native implementation with draft 2020-12 support; the schema itself is
 * operator config, compiled once at boot; a malformed schema is logged and the rule no-ops rather
 * than failing every request on an operator typo — the BlockedPatternRule bad-pattern idiom).
 * Live-editing the schema JSON via settings is deliberately NOT supported in this slice (compiling
 * arbitrary JSON per-request is a cost decision for a later slice); enabled/mode stay live like
 * every rule. Ruling G-C: ships {@code enabled:false}.
 */
@Component
public class JsonSchemaRule extends AbstractGuardrail {

    /** {@code pointsman.guardrails.rules.json-schema}; {@code schema} is the schema DOCUMENT as a JSON string. */
    @ConfigurationProperties("pointsman.guardrails.rules.json-schema")
    public record JsonSchemaProperties(Boolean enabled, String mode, String schema) {
        public JsonSchemaProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (schema == null) schema = "";
        }
    }

    private static final Logger log = LoggerFactory.getLogger(JsonSchemaRule.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final JsonSchema schema;   // null = unconfigured or malformed → no-op

    public JsonSchemaRule(JsonSchemaProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.schema = compile(props.schema());
    }

    private JsonSchema compile(String schemaJson) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return null;
        }
        try {
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(mapper.readTree(schemaJson));
        } catch (Exception e) {
            // LOUD by ruling: an operator who enabled ENFORCE schema validation with a schema that
            // failed to compile believes they are validating and they aren't — a lying config
            // surface in miniature. ERROR (not warn) at boot, naming the consequence, so the
            // misconfiguration is visible the moment it exists, not when bad JSON sails through.
            log.error("json-schema guardrail: configured schema is INVALID — this rule is a NO-OP "
                    + "and is NOT validating responses (an enabled rule that cannot run — fix the "
                    + "schema or disable the rule): {}", e.toString());
            return null;
        }
    }

    @Override public String name() { return "json-schema"; }

    /** UX-4: the schema is BOOT (compiled once; its own Javadoc excludes live editing) - write refused. */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.boot("schema", ParamDescriptor.Shape.STRING));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
    @Override public int order() { return 240; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        if (schema == null || ctx.response() == null || ctx.response().choices() == null) {
            return GuardrailDecision.ALLOW;
        }
        for (ChatChoice choice : ctx.response().choices()) {
            String content = choice.message() == null ? null : choice.message().content();
            if (content == null) {
                continue;
            }
            JsonNode node;
            try {
                node = mapper.readTree(FencedContent.jsonPayload(content));
            } catch (Exception e) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "response is not valid JSON (json-schema check)");
            }
            var errors = schema.validate(node);
            if (!errors.isEmpty()) {
                // content-safety: the COUNT of violations, never the payload or the messages
                return new GuardrailDecision.Block("guardrail_violation",
                        "response JSON failed schema validation (" + errors.size() + " violation"
                                + (errors.size() == 1 ? "" : "s") + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
