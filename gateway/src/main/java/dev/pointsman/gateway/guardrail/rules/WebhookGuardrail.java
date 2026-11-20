package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.ExternalGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailAuditor;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.GuardrailOutcome;
import dev.pointsman.gateway.guardrail.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * GR-4 — the {@code webhook} check: the BYO seam. POSTs a normalized payload to an
 * operator-configured URL and acts on the verdict — any in-house classifier, Presidio front, or
 * partner service plugs here with zero core changes.
 *
 * <h2>The wire contract</h2>
 * Request: {@code POST} JSON {@code {stage: "input"|"output", tenant, request, response?}} —
 * {@code response} only at OUTPUT stage. There is deliberately no metadata field (Group B's
 * verdict: the seam doesn't exist in the request path — it isn't invented on this wire either).
 * <b>The payload carries content — that is the point; it's a classifier.</b> Chain ordering
 * therefore matters: a webhook ordered after {@code pii} (order 300s) sees redacted content, one
 * before it sees raw content. Default {@code order()} is {@value #DEFAULT_ORDER} — after the whole
 * native pack — and operator-tunable per deployment.
 *
 * <p>Response: {@code {verdict: boolean, data?: {message?, count?}, transformed?:
 * {messages?: [{role,content}], choices?: [string]}}} — unknown fields ignored. A malformed
 * response body is "the check couldn't run" (the GR-1 path), NEVER a pass. A transform is
 * positional and text-only (G08, September 2026 review): {@code messages[i].content} replaces the
 * text of the request's message {@code i} and every other component of that message survives;
 * the returned {@code role} is ignored, a message the webhook did not return is kept, and one it
 * returned beyond the request's length is dropped with a WARN, because an external service can
 * change text but not roles or the number of turns.
 *
 * <h2>The disciplines</h2>
 * <ul>
 *   <li><b>External text never reaches the caller's wire</b>: {@code verdict:false} becomes a
 *       {@code Block} with OUR generic message; the webhook's own reason goes to the audit trail
 *       only, length-capped at {@value #REASON_CAP} chars — external text on our error wire is an
 *       injection surface.</li>
 *   <li><b>Transforms are content-level</b> — the rule rebuilds through Step 0's
 *       {@code withMessages}/{@code withChoices} helpers (registered in the preservation harness):
 *       an external service must not be able to strip {@code service_tier} from outside the
 *       codebase. {@code choices} replaces contents positionally (extras ignored, missing kept).
 *       A supplied {@code data.count} makes the Redact counted; without one, the
 *       {@code UNKNOWN_COUNT} degenerate — G-B′ built it for exactly this producer.</li>
 *   <li><b>URL trust</b>: ADMIN-gated global config, scheme-checked at use — {@code https}
 *       required unless the explicit dev flag ({@code pointsman.guardrails.webhook.allow-insecure-http})
 *       is on. No egress/private-range guard exists at HEAD (deferred in the plan doc, now with
 *       two consumers). Credentials are GLOBAL-only via {@link ExternalGuardrail}.</li>
 *   <li><b>One webhook instance in v1</b> — auto-discovery is one bean per class; multiple
 *       webhooks need dynamic rule registration (deferred honestly in the plan doc).</li>
 * </ul>
 * Ruling G-C: ships {@code enabled:false}.
 */
@Component
public class WebhookGuardrail extends ExternalGuardrail {

    private static final Logger log = LoggerFactory.getLogger(WebhookGuardrail.class);

    /** {@code pointsman.guardrails.rules.webhook}. */
    @ConfigurationProperties("pointsman.guardrails.rules.webhook")
    public record WebhookProperties(Boolean enabled, String mode, String url,
                                    String authHeaderName, String authHeaderValue,
                                    Integer timeoutMs, Boolean allowInsecureHttp) {
        public WebhookProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (url == null) url = "";
            if (authHeaderName == null || authHeaderName.isBlank()) authHeaderName = "Authorization";
            if (authHeaderValue == null) authHeaderValue = "";
            if (timeoutMs == null || timeoutMs <= 0) timeoutMs = DEFAULT_TIMEOUT_MS;
            if (allowInsecureHttp == null) allowInsecureHttp = false;
        }
    }

    static final int DEFAULT_ORDER = 500;
    static final int REASON_CAP = 200;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalCallTransport transport;
    private final String bootUrl;
    private final String bootAuthHeaderName;
    private final String bootAuthHeaderValue;
    private final boolean allowInsecureHttp;
    /** Optional (bare fixtures have none) — the capped-reason audit is best-effort evidence. */
    private GuardrailAuditor auditor;

    public WebhookGuardrail(WebhookProperties props, ExternalCallTransport transport) {
        super(props.enabled(), GuardrailMode.parse(props.mode()), props.timeoutMs());
        this.transport = transport;
        this.bootUrl = props.url();
        this.bootAuthHeaderName = props.authHeaderName();
        this.bootAuthHeaderValue = props.authHeaderValue();
        this.allowInsecureHttp = props.allowInsecureHttp();
    }

    /** Spring injection + test seam (public: the capping pin lives outside this package). */
    @Autowired(required = false)
    public void setGuardrailAuditor(GuardrailAuditor auditor) {
        this.auditor = auditor;
    }

    @Override public String name() { return "webhook"; }

    /** UX-4: live via globalParam (GR-4: credentials/URLs GLOBAL-only by ruling); auth-header-value
     *  is a SECRET (present-only on the wire, write-only in the editor). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.url("url").withDefault(bootUrl),
                ParamDescriptor.string("auth-header-name").withDefault(bootAuthHeaderName),
                ParamDescriptor.secret("auth-header-value",
                        !globalParam("auth-header-value", bootAuthHeaderValue).isBlank()),
                timeoutDescriptor());
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT, Stage.OUTPUT); }
    @Override public int order() { return DEFAULT_ORDER; }

    /** The honest streaming price, stated plainly: an enforcing OUTPUT webhook DEFEATS LIVE
     *  STREAMING for matched traffic — {@code stream:true} requests are buffered and replayed so
     *  the verdict precedes the first byte (A-G3). That is the cost of enforceable output
     *  classification, documented here and on the control surface — a trade, not a surprise. */
    @Override public boolean requiresBufferedStream() { return true; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String url = destination("url", bootUrl);
        if (url == null || url.isBlank()) {
            return GuardrailDecision.ALLOW;   // unconfigured → no-op (never fire on emptiness)
        }
        if (!url.startsWith("https://") && !(allowInsecureHttp && url.startsWith("http://"))) {
            // scheme misconfiguration = the check cannot run safely → the GR-1 path (loud, ruled)
            throw new IllegalStateException("webhook url scheme not permitted (https required; "
                    + "http only via the explicit dev flag)");
        }
        String authName = globalParam("auth-header-name", bootAuthHeaderName);
        String authValue = globalParam("auth-header-value", bootAuthHeaderValue);

        String body = payload(ctx);
        long t0 = System.nanoTime();
        String responseBody;
        try {
            responseBody = transport.post(url, authName, authValue, body, effectiveTimeoutMs());
        } finally {
            recordLatency(System.nanoTime() - t0);
        }
        return interpret(ctx, responseBody);
    }

    private String payload(GuardrailContext ctx) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("stage", ctx.stage() == Stage.OUTPUT ? "output" : "input");
            root.put("tenant", ctx.tenantId());
            root.set("request", mapper.valueToTree(ctx.request()));
            if (ctx.stage() == Stage.OUTPUT && ctx.response() != null) {
                root.set("response", mapper.valueToTree(ctx.response()));
            }
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("webhook payload build failed: " + e.getClass().getSimpleName());
        }
    }

    private GuardrailDecision interpret(GuardrailContext ctx, String responseBody) {
        JsonNode root;
        try {
            root = mapper.readTree(responseBody);
        } catch (Exception e) {
            throw new IllegalStateException("webhook response unparseable: " + e.getClass().getSimpleName());
        }
        if (root == null || !root.isObject() || !root.has("verdict") || !root.get("verdict").isBoolean()) {
            // malformed = "the check couldn't run" (the GR-1 path) — NEVER a pass
            throw new IllegalStateException("webhook response missing a boolean verdict");
        }
        if (!root.get("verdict").asBoolean()) {
            auditReason(ctx, root);
            // OUR generic message on the wire; the webhook's reason stays in audit (capped).
            return new GuardrailDecision.Block("guardrail_violation", "blocked by webhook guardrail " + name());
        }
        JsonNode transformed = root.get("transformed");
        if (transformed != null && transformed.isObject()) {
            int count = root.path("data").path("count").isInt()
                    ? root.path("data").path("count").asInt()
                    : GuardrailOutcome.UNKNOWN_COUNT;
            if (ctx.stage() == Stage.INPUT && transformed.get("messages") instanceof JsonNode m && m.isArray()) {
                return GuardrailDecision.Redact.request(withTransformedMessages(ctx.request(), m), count);
            }
            if (ctx.stage() == Stage.OUTPUT && transformed.get("choices") instanceof JsonNode c && c.isArray()
                    && ctx.response() != null) {
                return GuardrailDecision.Redact.response(withTransformedChoices(ctx.response(), c), count);
            }
        }
        return GuardrailDecision.ALLOW;
    }

    /** The capped external reason → audit trail ONLY (never the wire). */
    private void auditReason(GuardrailContext ctx, JsonNode root) {
        if (auditor == null) {
            return;
        }
        String reason = root.path("data").path("message").asText("");
        if (reason.length() > REASON_CAP) {
            reason = reason.substring(0, REASON_CAP);
        }
        auditor.record(ctx.tenantId(), name(), ctx.stage() == Stage.OUTPUT ? "output" : "input",
                "webhook_reason", mode(), java.util.Map.of("reason", reason));
    }

    /**
     * Step 0: withMessages — an external service must not strip untouched components. And since
     * G08, positional: the webhook's text is applied to the ORIGINAL message at the same index
     * through {@code withContent}, so images, tool calls, ids, names and reasoning survive; a
     * message the webhook did not return is kept as it was, and a message the webhook returned
     * beyond the request's length is ignored (an external service can change text, not invent
     * turns), and its role field is ignored for the same reason.
     */
    private ChatCompletionRequest withTransformedMessages(ChatCompletionRequest request, JsonNode messages) {
        List<ChatMessage> originals = request.messages();
        if (messages.size() != originals.size()) {
            log.warn("webhook guardrail '{}' returned {} messages for a request of {}: transforms are "
                    + "positional, extras are ignored and missing ones keep the original text",
                    name(), messages.size(), originals.size());
        }
        List<ChatMessage> out = new ArrayList<>(originals.size());
        for (int i = 0; i < originals.size(); i++) {
            ChatMessage orig = originals.get(i);
            if (i < messages.size()) {
                JsonNode m = messages.get(i);
                // the webhook's own role field is ignored: an external service changes text, not roles
                out.add(orig.withContent(m.path("content").asText("")));
            } else {
                out.add(orig);
            }
        }
        return request.withMessages(out);
    }

    /** Step 0: withChoices — contents replaced positionally; extras ignored, missing kept. */
    private ChatCompletionResponse withTransformedChoices(ChatCompletionResponse response, JsonNode contents) {
        List<ChatChoice> out = new ArrayList<>(response.choices().size());
        for (int i = 0; i < response.choices().size(); i++) {
            ChatChoice orig = response.choices().get(i);
            if (i < contents.size() && orig.message() != null) {
                out.add(new ChatChoice(orig.index(),
                        orig.message().withContent(contents.get(i).asText("")),   // G08
                        orig.finishReason()));
            } else {
                out.add(orig);
            }
        }
        return response.withChoices(out);
    }
}
