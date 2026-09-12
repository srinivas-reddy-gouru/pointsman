package dev.pointsman.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * The operator-curated model catalog — per-model metadata that powers capability-correct routing at
 * scale (see {@code docs/project/design/routing-model.md} §R3.5). Instead of hand-listing models into groups, each
 * model is tagged once with its attributes; groups become selectors over these tags, the constraint
 * filter reads {@code modality}/{@code params}/{@code context}, and tier downgrade reads {@code tier}.
 *
 * <pre>
 * pointsman:
 *   catalog:
 *     models:
 *       gpt-4o-mini:
 *         provider: openai
 *         family: gpt-4o
 *         tier: economy
 *         cost-per-1k: 0.0004
 *         modality: [text, image]
 *         context: 128000
 *         params: [tools, json]
 *         tags: [fast]
 * </pre>
 *
 * <p>Every field is optional. An <em>absent</em> {@code modality} means "unspecified" (the constraint
 * filter treats it as unknown, not as text-only), so an uncatalogued model is never wrongly excluded.
 */
@ConfigurationProperties(prefix = "pointsman.catalog")
public record CatalogProperties(Map<String, ModelMetadata> models) {

    public CatalogProperties {
        models = models == null ? Map.of() : models;
    }

    /**
     * Static attributes of one model. Live signals (latency, in-flight) live in the
     * {@code DeploymentRegistry}, not here.
     *
     * @param provider  the owning provider ({@code openai} / {@code anthropic} / …)
     * @param family    the model family ({@code gpt-4o}, {@code claude-haiku}) for prefix grouping
     * @param tier      the capability tier ({@code frontier} / {@code balanced} / {@code economy})
     * @param costPer1k blended USD per 1k tokens, for the {@code cost} strategy and budget bands
     * @param modality  accepted input modalities ({@code text}/{@code image}/{@code audio}); empty = unspecified
     * @param context   maximum context window in tokens
     * @param params    supported request params, READ AS CAPABILITY CLAIMS: {@code tools} and
     *                  {@code function_calling} map to {@code Feature.TOOLS}, {@code json} and
     *                  {@code json_mode} to {@code JSON_MODE}, {@code structured_outputs} to
     *                  {@code STRUCTURED_OUTPUTS}. Empty = unspecified, and unspecified means
     *                  NOT CLAIMED: a model that omits {@code tools} here is excluded from
     *                  E(r) for any request carrying tools. Unknown values are inert on read.
     *                  (Until the commit that added this line, the list was written by the
     *                  seed and never read - the javadoc promised a declaration the code did
     *                  not keep. It was left wrong on purpose until the behaviour was right.)
     * @param tags      free-form selector tags ({@code fast}, {@code coding}, …)
     */
    public record ModelMetadata(String provider, String family, String tier,
                                BigDecimal costPer1k, List<String> modality, Integer context,
                                List<String> params, List<String> tags,
                                /** A separate input ceiling below the shared {@code context}
                                 *  window, where the provider publishes one (V49). Null means none
                                 *  is known and the window is the ceiling. */
                                Integer maxInput,
                                /** Whether the provider REFUSES an over-ask or TRUNCATEs at the
                                 *  boundary (V49). Null reads as REFUSE. */
                                dev.pointsman.gateway.registry.ContextOverflow contextOverflow) {

        /** Pre-V49 shape: the yaml catalog and every existing fixture. No separate input ceiling,
         *  and the provider is assumed to refuse an over-ask rather than truncate. */
        public ModelMetadata(String provider, String family, String tier, BigDecimal costPer1k,
                             List<String> modality, Integer context, List<String> params,
                             List<String> tags) {
            this(provider, family, tier, costPer1k, modality, context, params, tags, null, null);
        }

        public ModelMetadata {
            modality = modality == null ? List.of() : List.copyOf(modality);
            params = params == null ? List.of() : List.copyOf(params);
            tags = tags == null ? List.of() : List.copyOf(tags);
            contextOverflow = contextOverflow == null
                    ? dev.pointsman.gateway.registry.ContextOverflow.REFUSE : contextOverflow;
        }

        /** Whether modality is declared at all (vs. unspecified — which the constraint filter treats as unknown). */
        public boolean hasModality() {
            return !modality.isEmpty();
        }

        public boolean supportsModality(String m) {
            return modality.contains(m);
        }

        /** Whether request params are declared at all. */
        public boolean hasParams() {
            return !params.isEmpty();
        }

        public boolean supportsParam(String p) {
            return params.contains(p);
        }
    }
}
