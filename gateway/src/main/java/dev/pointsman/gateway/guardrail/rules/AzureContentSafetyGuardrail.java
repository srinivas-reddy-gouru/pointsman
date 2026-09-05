package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatMessage;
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
import java.util.Map;
import java.util.Set;

/**
 * GR-6 vendor 3 — {@code azure-content-safety}: TWO checks as functions of ONE client on the GR-4
 * seam (still no transform). Contract pinned against the <b>Azure AI Content Safety REST API,
 * api-version 2024-09-01</b>, key auth via the {@code Ocp-Apim-Subscription-Key} header (the
 * vendor's auth shape — not bearer; the template's latitude):
 *
 * <ol>
 *   <li><b>Text analysis</b> (both stages): {@code POST {endpoint}/contentsafety/text:analyze}
 *       with {@code {text, categories:[...], outputType:"FourSeverityLevels"}} →
 *       {@code {categoriesAnalysis:[{category, severity}]}}. The vendor-specific difference from
 *       vendors 1–2: <b>no boolean verdict exists — severities (0/2/4/6) against a threshold ARE
 *       the verdict</b>. Fires when any requested category's severity ≥ {@code severity-threshold}
 *       (default {@value #DEFAULT_SEVERITY_THRESHOLD} = Azure's "medium"). Lower threshold =
 *       stricter; like the {@code categories} set it is GLOBAL-only for v1 (the clamp-direction
 *       finding awaits its ruling — this one MIN-clamps correctly, but the vendor params move
 *       together or not at all).</li>
 *   <li><b>Prompt Shield</b> (INPUT only — it classifies prompts, an output has none):
 *       {@code POST {endpoint}/contentsafety/text:shieldPrompt} with
 *       {@code {userPrompt, documents:[]}} → {@code {userPromptAnalysis:{attackDetected}}}.
 *       Boolean verdict; the {@code userPrompt} is the joined USER-role messages (system text is
 *       ours, not the attack surface). Toggled by the {@code prompt-shield} param (default on).</li>
 * </ol>
 *
 * <p><b>The mapping is on the outbound request</b>: the analyze body always NAMES the categories
 * we ask for (the configured set, defaulting to all four — never an implicit analyze-everything),
 * mapped from our lowercase vocabulary to Azure's PascalCase taxonomy explicitly (the GR-5
 * entity-map lesson). Two checks on the INPUT stage means up to two vendor calls, each bounded by
 * the live {@code timeout-ms} individually (worst case 2× the budget; stated here, where operators
 * read). Long inputs are sent AS-IS — Azure caps analyze at 10k characters and a vendor 400 is
 * "the check couldn't run" (GR-1's path); truncating before sending would be the silent-partial
 * shape ruled dishonest.
 *
 * <p>Everything else is the inherited template verbatim: a firing verdict blocks with OUR generic
 * envelope while the flagged categories/severities (and {@code prompt_attack}) go length-capped to
 * audit only — the six-surface sentinel including the audit sweep applies from birth; down/slow/
 * malformed → GR-1's path, never a pass; content leaves the process to the configured endpoint.
 * Ruling G-C: {@code enabled:false}; MONITOR-first.
 */
@Component
public class AzureContentSafetyGuardrail extends ExternalGuardrail {

    /** {@code pointsman.guardrails.rules.azure-content-safety}. */
    @ConfigurationProperties("pointsman.guardrails.rules.azure-content-safety")
    public record AzureContentSafetyProperties(Boolean enabled, String mode, String url,
                                               String apiKey, Integer timeoutMs) {
        public AzureContentSafetyProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "monitor";   // MONITOR-first doctrine
            if (url == null) url = "";      // the resource endpoint is per-deployment — no sane default
            if (apiKey == null) apiKey = "";
            if (timeoutMs == null || timeoutMs <= 0) timeoutMs = DEFAULT_TIMEOUT_MS;
        }
    }

    static final int REASON_CAP = 200;
    static final int DEFAULT_SEVERITY_THRESHOLD = 4;
    static final String API_VERSION = "2024-09-01";

    /** Our lowercase vocabulary → Azure's PascalCase taxonomy, explicit (the GR-5 lesson). */
    private static final Map<String, String> CATEGORY_OF = Map.of(
            "hate", "Hate",
            "selfharm", "SelfHarm",
            "sexual", "Sexual",
            "violence", "Violence");

    /** The canonical request order — the outbound wire must be deterministic, never keySet() luck. */
    private static final List<String> CATEGORY_ORDER = List.of("hate", "selfharm", "sexual", "violence");

    /** Empty = check ALL categories. One constant, read fallback AND descriptor default. */
    private static final Set<String> NO_CATEGORY_FILTER = Set.of();

    /** Prompt-shield is on unless switched off. One constant, read fallback AND descriptor default. */
    private static final boolean PROMPT_SHIELD_BY_DEFAULT = true;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalCallTransport transport;
    private final String bootUrl;
    private final String bootApiKey;
    private GuardrailAuditor auditor;

    public AzureContentSafetyGuardrail(AzureContentSafetyProperties props, ExternalCallTransport transport) {
        super(props.enabled(), GuardrailMode.parse(props.mode()), props.timeoutMs());
        this.transport = transport;
        this.bootUrl = props.url();
        this.bootApiKey = props.apiKey();
    }

    /** Spring injection + test seam (the audit sweep lives outside this package). */
    @Autowired(required = false)
    public void setGuardrailAuditor(GuardrailAuditor auditor) {
        this.auditor = auditor;
    }

    @Override public String name() { return "azure-content-safety"; }

    /** UX-4: severity-threshold is the enum-shaped int {0,2,4,6} and, with categories, UNRULED
     *  (the vendor params move together or not at all); categories is a CLOSED four-member set.
     *  The {0,2,4,6} narrowing is lossless ONLY under the pinned api-version's FourSeverityLevels
     *  contract (vendor returns even severities, so 3 behaves as 4) - if the api-version ever
     *  moves, revisit this vocabulary rather than inheriting it. */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.url("url").withDefault(bootUrl),
                ParamDescriptor.secret("api-key", !globalParam("api-key", bootApiKey).isBlank()),
                // Integer default deliberately: the read path is intParam (the enum-shaped-int
                // tangle noted above), and the default's type is what routes the projection's read
                ParamDescriptor.enumOf("severity-threshold", java.util.List.of("0", "2", "4", "6"),
                        ParamDescriptor.Clamp.UNRULED).withDefault(DEFAULT_SEVERITY_THRESHOLD),
                // Members derived from the SAME map/order the outbound wire uses - a fifth
                // category added there appears here without a second edit.
                ParamDescriptor.stringSet("categories",
                        CATEGORY_ORDER.stream().map(CATEGORY_OF::get).toList(),
                        ParamDescriptor.Clamp.UNRULED).withDefault(List.copyOf(NO_CATEGORY_FILTER)),
                ParamDescriptor.bool("prompt-shield").withDefault(PROMPT_SHIELD_BY_DEFAULT),
                timeoutDescriptor());
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT, Stage.OUTPUT); }
    @Override public int order() { return 530; }   // the external neighborhood

    /** The streaming price (the standing note): an enforcing OUTPUT verdict buffers matched streams. */
    @Override public boolean requiresBufferedStream() { return true; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String text = textFor(ctx);
        if (text.isBlank()) {
            return GuardrailDecision.ALLOW;
        }
        List<String> hits = new ArrayList<>();
        analyze(text, hits);
        if (ctx.stage() == Stage.INPUT && promptShieldEnabled()) {
            shieldPrompt(userText(ctx), hits);
        }
        if (hits.isEmpty()) {
            return GuardrailDecision.ALLOW;
        }
        auditHits(ctx, hits);
        // OUR generic envelope — the vendor's category/severity detail stays in audit (capped).
        return new GuardrailDecision.Block("guardrail_violation",
                "blocked by azure-content-safety guardrail");
    }

    /** Check 1 — text:analyze. Severity ≥ threshold on any REQUESTED category fires. */
    private void analyze(String text, List<String> hits) {
        ObjectNode body = mapper.createObjectNode();
        body.put("text", text);
        // the mapping-on-outbound pin: the request NAMES what we ask — never analyze-everything
        ArrayNode categories = body.putArray("categories");
        Set<String> requested = configuredCategories();
        requested.forEach(c -> categories.add(CATEGORY_OF.get(c)));
        body.put("outputType", "FourSeverityLevels");

        JsonNode root = call("/contentsafety/text:analyze", body.toString());
        JsonNode analysis = root.path("categoriesAnalysis");
        if (!analysis.isArray()) {
            // Azure has no boolean verdict — categoriesAnalysis IS the verdict surface; its
            // absence is malformed = "the check couldn't run" (GR-1's path), never a pass
            throw new IllegalStateException("azure-content-safety response missing categoriesAnalysis");
        }
        int threshold = severityThreshold();
        for (JsonNode entry : analysis) {
            String category = entry.path("category").asText("");
            int severity = entry.path("severity").asInt(0);
            if (severity >= threshold && requested.contains(category.toLowerCase(Locale.ROOT))) {
                hits.add(category + ":" + severity);
            }
        }
    }

    /** Check 2 — text:shieldPrompt (INPUT only). The vendor's boolean {@code attackDetected}. */
    private void shieldPrompt(String userPrompt, List<String> hits) {
        if (userPrompt.isBlank()) {
            return;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("userPrompt", userPrompt);
        body.putArray("documents");

        JsonNode root = call("/contentsafety/text:shieldPrompt", body.toString());
        JsonNode analysis = root.path("userPromptAnalysis").path("attackDetected");
        if (!analysis.isBoolean()) {
            throw new IllegalStateException("azure-content-safety response missing userPromptAnalysis.attackDetected");
        }
        if (analysis.asBoolean()) {
            hits.add("prompt_attack");
        }
    }

    /** One transport call to one function of the client — each bounded by the live timeout. */
    private JsonNode call(String path, String body) {
        String base = globalParam("url", bootUrl);
        String url = trimSlash(base) + path + "?api-version=" + API_VERSION;
        long t0 = System.nanoTime();
        final String response;
        try {
            response = transport.post(url, "Ocp-Apim-Subscription-Key",
                    globalParam("api-key", bootApiKey), body, effectiveTimeoutMs());
        } finally {
            recordLatency(System.nanoTime() - t0);
        }
        try {
            JsonNode root = mapper.readTree(response);
            if (root == null) {
                throw new IllegalStateException("azure-content-safety response empty");
            }
            return root;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("azure-content-safety response unparseable: " + e.getClass().getSimpleName());
        }
    }

    /** What fired (vendor taxonomy + severity, not content) → capped audit only. */
    private void auditHits(GuardrailContext ctx, List<String> hits) {
        if (auditor == null) {
            return;
        }
        String detail = String.join(",", hits);
        if (detail.length() > REASON_CAP) {
            detail = detail.substring(0, REASON_CAP);
        }
        auditor.record(ctx.tenantId(), name(), ctx.stage() == Stage.OUTPUT ? "output" : "input",
                "moderation_categories", mode(), Map.of("categories", detail));
    }

    /** The requested category set — configured (GLOBAL-only, v1) or all four by default —
     *  always in canonical order so the outbound request is deterministic. */
    private Set<String> configuredCategories() {
        Set<String> raw = settings() == null ? NO_CATEGORY_FILTER
                : settings().stringSetParam(name(), "categories", NO_CATEGORY_FILTER);
        Set<String> lower = new LinkedHashSet<>();
        raw.forEach(c -> lower.add(c.toLowerCase(Locale.ROOT)));
        Set<String> known = new LinkedHashSet<>();
        for (String c : CATEGORY_ORDER) {
            if (lower.isEmpty() || lower.contains(c)) {
                known.add(c);
            }
        }
        return known;
    }

    private int severityThreshold() {
        return settings() == null ? DEFAULT_SEVERITY_THRESHOLD
                : settings().intParam(name(), "severity-threshold", DEFAULT_SEVERITY_THRESHOLD);
    }

    private boolean promptShieldEnabled() {
        return settings() == null
                || settings().boolParam(name(), "prompt-shield", PROMPT_SHIELD_BY_DEFAULT);
    }

    private static String trimSlash(String base) {
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /** The analyze text: joined conversation at INPUT, joined choice contents at OUTPUT. */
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

    /** The shield's userPrompt: USER-role messages only — system text is ours, not the attack surface. */
    private static String userText(GuardrailContext ctx) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : ctx.request().messages()) {
            if ("user".equalsIgnoreCase(m.role()) && m.content() != null) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(m.content());
            }
        }
        return sb.toString();
    }
}
