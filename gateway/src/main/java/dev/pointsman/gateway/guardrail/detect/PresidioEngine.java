package dev.pointsman.gateway.guardrail.detect;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * GR-5 — the Presidio-backed {@link PiiEngine}: the differentiator (Portkey's PII is a paid remote
 * call; this is a self-hosted local classifier behind the SAME rules, clamps, and disclosure).
 *
 * <p><b>The Ruling R lineage, now literal:</b> "a failing PII redactor currently lets traffic
 * through" was G-2's motivating hypothetical — the case the whole fail-behavior arc was built for.
 * With Presidio the PII redactor genuinely CAN be down, and GR-1 answers it: a down/slow/malformed
 * analyzer throws from here, and effective-ENFORCE fails CLOSED ({@code guardrail_unavailable})
 * while MONITOR fails open with the GR-2 {@code degraded=pii:open} disclosure.
 *
 * <p><b>Analyzer-only; replacement is local and ours.</b> Only the analyzer is called (the
 * anonymizer is deliberately not integrated — one network call, and the transform provably never
 * contains external text: the GR-4 external-text ruling satisfied by construction). Contract pinned
 * against the <b>Presidio 2.x analyzer REST API</b>: {@code POST /analyze} with
 * {@code {text, language, entities, score_threshold?}} → {@code [{entity_type, start, end, score}]}.
 * The request NAMES the wanted entities (mapped from the rule's {@code types} + the verbatim
 * {@code extra-entities} param) — never analyze-everything-and-filter.
 *
 * <p><b>Span replacement is two-pass</b>: MERGE ascending (overlapping spans UNION into the
 * leftmost winner — no character Presidio detected ever survives redaction; a dropped partial
 * overlap would be the redactor knowingly shipping the tail of its own finding, the max-urls
 * silent-partial shape ruled dishonest), then REPLACE descending start-offset so replacements never
 * invalidate remaining spans' offsets. The merged mask keeps the leftmost winner's type label —
 * over-redaction under one label is fine: the CONTENT is what matters, the label is cosmetic.
 * Pinned by the exact-string overlap fixture (contained case) and the partial-overlap union
 * fixture; the ascending-order-replacement and revert-to-drop mutations redden them.
 *
 * <p><b>Content leaves the process</b> — the payload carries message/choice text to the configured
 * analyzer endpoint; it is self-hosted and operator-configured, but that is a statement of trust,
 * not a secret (the webhook's honesty rule applied here). Engine knobs live on the {@code pii}
 * settings row (the engine is shared by both PII rules): live {@code timeout-ms}, global-only
 * {@code api-key} (sent as the one configured header; the GR-4 five-surface sentinel applies
 * verbatim), {@code extra-entities}, {@code score-threshold}.
 */
public final class PresidioEngine implements PiiEngine {

    /** The explicit type mapping (Phase-0-confirmed set; never analyze-everything-and-filter). */
    static final Map<PiiPatterns.Type, String> ENTITY_OF = Map.of(
            PiiPatterns.Type.EMAIL, "EMAIL_ADDRESS",
            PiiPatterns.Type.SSN, "US_SSN",
            PiiPatterns.Type.PHONE, "PHONE_NUMBER",
            PiiPatterns.Type.CREDIT_CARD, "CREDIT_CARD");

    private static final String SETTINGS_KEY = "pii";   // engine knobs ride the pii rule's row

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalCallTransport transport;
    private final GuardrailSettings settings;   // nullable (bare fixtures) → boot values
    private final String analyzerUrl;
    private final String bootApiKey;
    private final String bootApiKeyHeader;
    private final int bootTimeoutMs;

    /** Nullable (bare fixtures): the GR-4 latency metric is best-effort, never load-bearing. */
    private final io.micrometer.core.instrument.MeterRegistry meters;

    /** Fixture shape (no metrics). */
    public PresidioEngine(ExternalCallTransport transport, GuardrailSettings settings,
                          String analyzerUrl, String bootApiKey, String bootApiKeyHeader,
                          int bootTimeoutMs) {
        this(transport, settings, analyzerUrl, bootApiKey, bootApiKeyHeader, bootTimeoutMs, null);
    }

    public PresidioEngine(ExternalCallTransport transport, GuardrailSettings settings,
                          String analyzerUrl, String bootApiKey, String bootApiKeyHeader,
                          int bootTimeoutMs, io.micrometer.core.instrument.MeterRegistry meters) {
        this.transport = transport;
        this.settings = settings;
        this.analyzerUrl = analyzerUrl;
        this.bootApiKey = bootApiKey == null ? "" : bootApiKey;
        this.bootApiKeyHeader = bootApiKeyHeader == null || bootApiKeyHeader.isBlank()
                ? "X-API-Key" : bootApiKeyHeader;
        this.bootTimeoutMs = bootTimeoutMs <= 0 ? 3_000 : bootTimeoutMs;
        this.meters = meters;
    }

    /** UX-4: presence of a credential, never its value (the descriptor projection serves this). */
    public boolean hasApiKey() {
        return !apiKey().isBlank();
    }

    /** GR-7: the live analyzer timeout, for the health surface's headroom math (the budget
     *  actually in force beside the percentiles — rides the pii row like every engine knob). */
    public int liveTimeoutMs() {
        return timeoutMs();
    }

    private record Span(String entity, int start, int end) { }

    @Override
    public PiiPatterns.RedactionResult redact(String text, Set<PiiPatterns.Type> types) {
        if (text == null || text.isEmpty()) {
            return new PiiPatterns.RedactionResult(text, false, 0);
        }
        List<Span> spans = analyze(text, types);
        if (spans.isEmpty()) {
            return new PiiPatterns.RedactionResult(text, false, 0);
        }
        // Pass 1 — MERGE ascending: an overlapping span EXTENDS the kept one to the union (no
        // detected character survives redaction — a dropped partial overlap would ship the tail of
        // an entity Presidio found, the silent-partial shape ruled dishonest). The mask keeps the
        // leftmost winner's label: over-redaction under one label is fine — the content is what
        // matters, the label is cosmetic.
        spans.sort((a, b) -> Integer.compare(a.start(), b.start()));
        List<Span> kept = new ArrayList<>(spans.size());
        for (Span s : spans) {
            if (s.start() < 0 || s.end() > text.length() || s.start() >= s.end()) {
                continue;   // defensive: a span outside the text is malformed — skip it, never crash
            }
            Span last = kept.isEmpty() ? null : kept.get(kept.size() - 1);
            if (last != null && s.start() < last.end()) {
                if (s.end() > last.end()) {   // partial overlap → union-merge into the winner
                    kept.set(kept.size() - 1, new Span(last.entity(), last.start(), s.end()));
                }
                continue;   // contained duplicate → already fully covered
            }
            kept.add(s);
        }
        // Pass 2 — REPLACE descending: offsets of remaining spans stay valid throughout.
        StringBuilder out = new StringBuilder(text);
        for (int i = kept.size() - 1; i >= 0; i--) {
            Span s = kept.get(i);
            out.replace(s.start(), s.end(), "[REDACTED_" + label(s.entity()) + "]");
        }
        return new PiiPatterns.RedactionResult(out.toString(), !kept.isEmpty(), kept.size());
    }

    @Override
    public Optional<PiiPatterns.Type> detect(String text, Set<PiiPatterns.Type> types) {
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        for (Span s : analyze(text, types)) {
            for (var e : ENTITY_OF.entrySet()) {
                if (e.getValue().equals(s.entity()) && types.contains(e.getKey())) {
                    return Optional.of(e.getKey());
                }
            }
        }
        return Optional.empty();
    }

    /** Our mask label: the rule's own type name where mapped, else the Presidio entity verbatim. */
    private static String label(String presidioEntity) {
        for (var e : ENTITY_OF.entrySet()) {
            if (e.getValue().equals(presidioEntity)) {
                return e.getKey().name();
            }
        }
        return presidioEntity;
    }

    private List<Span> analyze(String text, Set<PiiPatterns.Type> types) {
        Set<String> entities = new LinkedHashSet<>();
        for (PiiPatterns.Type t : types) {
            String mapped = ENTITY_OF.get(t);
            if (mapped != null) {
                entities.add(mapped);
            }
        }
        extraEntities().forEach(entities::add);
        if (entities.isEmpty()) {
            return List.of();
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("text", text);
        body.put("language", "en");
        ArrayNode arr = body.putArray("entities");
        entities.forEach(arr::add);
        double threshold = scoreThreshold();
        if (threshold > 0) {
            body.put("score_threshold", threshold);
        }
        // GR-4's seam contract includes the latency metric: the SAME timer name the external rules
        // use, so a slow analyzer shows on the same surface before it becomes a timeout storm.
        long t0 = System.nanoTime();
        final String response;
        try {
            response = transport.post(analyzerUrl, apiKeyHeader(), apiKey(),
                    body.toString(), timeoutMs());
        } finally {
            if (meters != null) {
                io.micrometer.core.instrument.Timer
                        .builder("gateway.guardrail.external.duration")
                        .description("External guardrail call latency")
                        .tag("name", SETTINGS_KEY)
                        .publishPercentiles(0.5, 0.99)   // GR-7: one timer, one behavior — both
                        .register(meters)                // build sites publish p50/p99 uniformly
                        .record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
            }
        }
        return parse(response);
    }

    private List<Span> parse(String response) {
        JsonNode root;
        try {
            root = mapper.readTree(response);
        } catch (Exception e) {
            throw new IllegalStateException("presidio response unparseable: " + e.getClass().getSimpleName());
        }
        if (root == null || !root.isArray()) {
            // malformed = "the check couldn't run" (GR-1's path) — never a silent no-findings
            throw new IllegalStateException("presidio response is not the analyzer array");
        }
        List<Span> spans = new ArrayList<>(root.size());
        for (JsonNode n : root) {
            if (n.path("start").isInt() && n.path("end").isInt()) {
                spans.add(new Span(n.path("entity_type").asText(""), n.get("start").asInt(), n.get("end").asInt()));
            }
        }
        return spans;
    }

    // ── knobs (the pii row; boot fallbacks) ──────────────────────────────────

    private int timeoutMs() {
        return settings == null ? bootTimeoutMs : settings.intParam(SETTINGS_KEY, "timeout-ms", bootTimeoutMs);
    }

    private String apiKey() {
        return settings == null ? bootApiKey : settings.stringParam(SETTINGS_KEY, "api-key", bootApiKey);
    }

    private String apiKeyHeader() {
        return settings == null ? bootApiKeyHeader
                : settings.stringParam(SETTINGS_KEY, "api-key-header", bootApiKeyHeader);
    }

    private Set<String> extraEntities() {
        if (settings == null) {
            return Set.of();
        }
        Set<String> raw = settings.stringSetParam(SETTINGS_KEY, "extra-entities", Set.of());
        // stringSetParam lower-cases; Presidio entity names are UPPER — normalize back
        Set<String> upper = new LinkedHashSet<>();
        raw.forEach(x -> upper.add(x.toUpperCase(java.util.Locale.ROOT)));
        return upper;
    }

    private double scoreThreshold() {
        if (settings == null) {
            return 0;
        }
        int pct = settings.intParam(SETTINGS_KEY, "score-threshold-pct", 0);
        return pct <= 0 ? 0 : Math.min(pct, 100) / 100.0;
    }

    /** For the engine-switch pin: which analyzer this engine points at. */
    public String analyzerUrl() {
        return analyzerUrl;
    }
}
