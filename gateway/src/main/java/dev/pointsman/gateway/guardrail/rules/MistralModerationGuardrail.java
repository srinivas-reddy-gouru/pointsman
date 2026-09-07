package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.ExternalGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailAuditor;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * GR-6 vendor 2 — {@code mistral-moderation}: the second data point that the vendor-client pattern
 * generalizes. Same seam disciplines as vendor 1; the vendor-specific difference is the verdict
 * derivation. Contract pinned against the <b>Mistral Moderations API (v1,
 * mistral-moderation-latest)</b>: {@code POST /v1/moderations} with {@code {model, input:[text]}}
 * → {@code {results:[{categories:{name:bool}, category_scores}]}} — <b>Mistral returns NO
 * top-level {@code flagged} boolean</b>: the verdict is derived as any-category-true (narrowed by
 * the GLOBAL-only {@code categories} param when set, same clamp-direction caveat as vendor 1).
 * A response missing {@code results[0].categories} is malformed → GR-1's couldn't-run path.
 *
 * <p>Everything else is the inherited template verbatim: bearer auth on the GR-4 transport (live
 * {@code timeout-ms}, socket-level cancellation, class-name-only errors, the shared latency
 * timer); a firing verdict blocks with OUR generic envelope while the flagged category names go
 * length-capped to audit only (the five-surface sentinel including the AUDIT sweep applies from
 * birth); content leaves the process to the configured endpoint; ENFORCE fails closed on outage,
 * MONITOR fails open with the disclosure. Ruling G-C: {@code enabled:false}; MONITOR-first.
 */
@Component
public class MistralModerationGuardrail extends ExternalGuardrail {

    /** {@code pointsman.guardrails.rules.mistral-moderation}. */
    @ConfigurationProperties("pointsman.guardrails.rules.mistral-moderation")
    public record MistralModerationProperties(Boolean enabled, String mode, String url,
                                              String apiKey, String model, Integer timeoutMs) {
        public MistralModerationProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "monitor";   // MONITOR-first doctrine
            if (url == null || url.isBlank()) url = "https://api.mistral.ai/v1/moderations";
            if (apiKey == null) apiKey = "";
            if (model == null || model.isBlank()) model = "mistral-moderation-latest";
            if (timeoutMs == null || timeoutMs <= 0) timeoutMs = DEFAULT_TIMEOUT_MS;
        }
    }

    static final int REASON_CAP = 200;

    private final ObjectMapper mapper = new ObjectMapper();
    /** Empty = flag on ANY category. One constant, read fallback AND descriptor default. */
    private static final java.util.Set<String> NO_CATEGORY_FILTER = java.util.Set.of();

    private final ExternalCallTransport transport;
    private final String bootUrl;
    private final String bootApiKey;
    private final String bootModel;
    private GuardrailAuditor auditor;

    public MistralModerationGuardrail(MistralModerationProperties props, ExternalCallTransport transport) {
        super(props.enabled(), GuardrailMode.parse(props.mode()), props.timeoutMs());
        this.transport = transport;
        this.bootUrl = props.url();
        this.bootApiKey = props.apiKey();
        this.bootModel = props.model();
    }

    /** Spring injection + test seam (the audit sweep lives outside this package). */
    @Autowired(required = false)
    public void setGuardrailAuditor(GuardrailAuditor auditor) {
        this.auditor = auditor;
    }

    @Override public String name() { return "mistral-moderation"; }

    /** UX-4: same shape family as vendor 1 (categories UNRULED; api-key secret). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.url("url").withDefault(bootUrl),
                ParamDescriptor.secret("api-key", !globalParam("api-key", bootApiKey).isBlank()),
                ParamDescriptor.string("model").withDefault(bootModel),
                ParamDescriptor.stringSet("categories", null, ParamDescriptor.Clamp.UNRULED)
                        .withDefault(java.util.List.copyOf(NO_CATEGORY_FILTER)),
                timeoutDescriptor());
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT, Stage.OUTPUT); }
    @Override public int order() { return 520; }   // the external neighborhood

    /** The streaming price (the standing note): an enforcing OUTPUT verdict buffers matched streams. */
    @Override public boolean requiresBufferedStream() { return true; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String text = textFor(ctx);
        if (text.isBlank()) {
            return GuardrailDecision.ALLOW;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("model", globalParam("model", bootModel));
        body.putArray("input").add(text);

        long t0 = System.nanoTime();
        final String response;
        try {
            response = transport.post(globalParam("url", bootUrl), "Authorization",
                    bearer(globalParam("api-key", bootApiKey)), body.toString(), effectiveTimeoutMs());
        } finally {
            recordLatency(System.nanoTime() - t0);
        }
        return interpret(ctx, response);
    }

    private GuardrailDecision interpret(GuardrailContext ctx, String response) {
        JsonNode root;
        try {
            root = mapper.readTree(response);
        } catch (Exception e) {
            throw new IllegalStateException("mistral-moderation response unparseable: " + e.getClass().getSimpleName());
        }
        JsonNode categories = root == null ? null : root.path("results").path(0).path("categories");
        if (categories == null || !categories.isObject()) {
            // Mistral has NO top-level flagged — categories IS the verdict surface; its absence is
            // malformed = "the check couldn't run" (GR-1's path), never a pass
            throw new IllegalStateException("mistral-moderation response missing results[0].categories");
        }
        Set<String> configured = configuredCategories();
        List<String> hits = new ArrayList<>();
        categories.properties().forEach(e -> {
            if (e.getValue().asBoolean(false)
                    && (configured.isEmpty() || configured.contains(e.getKey().toLowerCase(Locale.ROOT)))) {
                hits.add(e.getKey());
            }
        });
        if (hits.isEmpty()) {
            return GuardrailDecision.ALLOW;   // any-category-true is the derived verdict
        }
        auditCategories(ctx, hits);
        // OUR generic envelope — the vendor's category detail stays in audit (capped).
        return new GuardrailDecision.Block("guardrail_violation",
                "blocked by mistral-moderation guardrail");
    }

    /** The flagged category NAMES (vendor taxonomy, not content) → capped audit only. */
    private void auditCategories(GuardrailContext ctx, List<String> hits) {
        if (auditor == null) {
            return;
        }
        String detail = String.join(",", hits);
        if (detail.length() > REASON_CAP) {
            detail = detail.substring(0, REASON_CAP);
        }
        auditor.record(ctx.tenantId(), name(), ctx.stage() == Stage.OUTPUT ? "output" : "input",
                "moderation_categories", mode(), java.util.Map.of("categories", detail));
    }

    private Set<String> configuredCategories() {
        Set<String> raw = settings() == null ? NO_CATEGORY_FILTER
                : settings().stringSetParam(name(), "categories", NO_CATEGORY_FILTER);
        Set<String> lower = new LinkedHashSet<>();
        raw.forEach(c -> lower.add(c.toLowerCase(Locale.ROOT)));
        return lower;
    }

    private static String bearer(String key) {
        return key == null || key.isBlank() ? "" : "Bearer " + key;
    }

    private static String textFor(GuardrailContext ctx) {
        if (ctx.stage() == Stage.OUTPUT) {
            if (ctx.response() == null || ctx.response().choices() == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            // Review finding 8.6: content PLUS tool-call arguments. A tool-call-only answer has a
            // null content(), so this read blank and inspect() allowed on the blank string without
            // calling the vendor at all - harmful text the model composed into function.arguments
            // passed unexamined. The arguments are a JSON string whose values are the prose the
            // classifier is for; the JSON punctuation around them is noise a text classifier
            // tolerates, and scoring it beats not scoring it. Ruled: send scannable, as INPUT does.
            for (ChatChoice c : ctx.response().choices()) {
                String text = dev.pointsman.gateway.guardrail.GuardrailText.scannable(c.message());
                if (!text.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        return TextChecks.joined(ctx.request().messages());
    }
}
