package dev.pointsman.gateway.registry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The DATA-PLANE view of the model registry: one immutable value built from a single control-plane
 * read (Postgres) or the yaml seed, swapped whole into {@link ModelRegistry}. The request hot path
 * reads ONLY this — never the registry tables — which is the plane-separation invariant that keeps a
 * future physical control-plane split cheap.
 *
 * <p>Plain values only (no JPA types), defensively copied, safe to share across virtual threads.
 *
 * @param version           the {@code registry_version} this snapshot was built from; {@code -1}
 *                          marks the yaml SEED (pre-registry — DB unreachable or table empty), so
 *                          the {@code gateway.registry.version} gauge can't confuse "serving yaml"
 *                          with "converged at version 0"
 * @param models            canonical model id → entry (enabled rows only; disabled models are
 *                          invisible to the data plane by construction)
 * @param aliases           alias → canonical model id
 * @param routingPatterns   compiled patterns in declaration order; DB-row patterns name their model,
 *                          yaml-rule patterns name only a provider ({@code modelId} null)
 * @param providerFallbacks provider name → its substitute model for the fallback chain (still
 *                          yaml-sourced this phase; a dedicated column is a Phase 2+ follow-up)
 * @param providers         provider name → entry (Phase 2): adapter type, base_url, quirks, and
 *                          credential PRESENCE — the snapshot never carries a secret, only whether
 *                          the referenced env var resolved at build time
 */
public record RegistrySnapshot(
        long version,
        Map<String, ModelEntry> models,
        Map<String, String> aliases,
        List<RoutingPattern> routingPatterns,
        Map<String, String> providerFallbacks,
        Map<String, ProviderEntry> providers) {

    /** Marks a yaml-seeded snapshot (DB unreachable or registry empty). */
    public static final long SEED_VERSION = -1L;

    public RegistrySnapshot {
        models = Map.copyOf(models);
        aliases = Map.copyOf(aliases);
        routingPatterns = List.copyOf(routingPatterns);
        providerFallbacks = Map.copyOf(providerFallbacks);
        providers = Map.copyOf(providers);
    }

    /**
     * Everything the data plane needs to know about one provider — a plain value, no JPA. The
     * credential POINTER is never the credential: {@code credentialRef} names an env var
     * (e.g. {@code env:NAME} — not a secret), and {@code credentialPresent} records whether that
     * ref resolved when the snapshot was built, so routing/health can reason about it without the
     * secret entering the snapshot.
     *
     * <p>{@code extraHeaders} is operator-supplied and rides to the wire as stored. The write
     * path refuses credential-shaped names (see {@code CREDENTIAL_SHAPED_HEADERS} in
     * RegistryProviderAdminService), but a name check is not a secret boundary — a secret pasted
     * under an unlisted name reaches this snapshot. The structural fix (env: indirection on
     * header values) is filed for after the tools arc.
     */
    public record ProviderEntry(
            String name,
            String adapterType,
            String baseUrl,
            Map<String, Object> quirks,
            Map<String, Object> extraHeaders,
            Integer timeoutMs,
            boolean enabled,
            String credentialRef,
            boolean credentialPresent) {

        public ProviderEntry {
            quirks = quirks == null ? Map.of() : Map.copyOf(quirks);
            extraHeaders = extraHeaders == null ? Map.of() : Map.copyOf(extraHeaders);
        }
    }

    /**
     * Everything the data plane needs to know about one model — a plain value, no JPA.
     *
     * <p>V11 additions: {@code lifecycle}/{@code retirementDate}/{@code successorModel} (the
     * lifecycle state + one-hop successor edge, REQ-REG-01), {@code family} (similarity), and the
     * {@code capabilityVector} parsed ONCE at snapshot build (REQ-REG-02 — an unparseable row
     * loads {@link CapabilityVector#NONE}, WARN + drift event, never boot-blocking).
     */
    public record ModelEntry(
            String provider,
            String modelId,
            BigDecimal inputPer1k,
            BigDecimal outputPer1k,
            Integer contextWindow,
            Integer maxOutput,
            Map<String, Object> capabilities,
            String fallbackModel,
            Instant deprecatedAt,
            List<String> tags,
            Lifecycle lifecycle,
            Instant retirementDate,
            String successorModel,
            String family,
            CapabilityVector capabilityVector,

            /** Per-1k rate for prompt tokens served from the provider's cache. NULL means UNDECLARED,
             *  and undeclared prices at {@code inputPer1k} — see {@link #cacheReadRate()}. */
            BigDecimal cacheReadPer1k,

            /** Per-1k rate for prompt tokens written INTO the provider's cache, normally a premium
             *  over input. NULL means UNDECLARED and prices at {@code inputPer1k}. */
            BigDecimal cacheWritePer1k) {

        public ModelEntry {
            capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
            tags = tags == null ? List.of() : List.copyOf(tags);
            lifecycle = lifecycle == null ? Lifecycle.ACTIVE : lifecycle;
            capabilityVector = capabilityVector == null
                    ? CapabilityVector.parse(capabilities, contextWindow, maxOutput)
                    : capabilityVector;
        }

        /** Pre-cache-pricing shape: cache rates undeclared, so cached tokens price as input. */
        public ModelEntry(String provider, String modelId, BigDecimal inputPer1k,
                          BigDecimal outputPer1k, Integer contextWindow, Integer maxOutput,
                          Map<String, Object> capabilities, String fallbackModel,
                          Instant deprecatedAt, List<String> tags, Lifecycle lifecycle,
                          Instant retirementDate, String successorModel, String family,
                          CapabilityVector capabilityVector) {
            this(provider, modelId, inputPer1k, outputPer1k, contextWindow, maxOutput, capabilities,
                    fallbackModel, deprecatedAt, tags, lifecycle, retirementDate, successorModel,
                    family, capabilityVector, null, null);
        }

        /**
         * THE UNDECLARED-RATE RULING: a cached read with no declared rate prices at the ORDINARY
         * INPUT RATE, not at zero.
         *
         * <p>Base input reproduces today's arithmetic exactly and is wrong in the SAFE direction —
         * it overstates, so a budget refuses early rather than late. Zero would re-introduce, by
         * default, the very defect the Anthropic finding just removed.
         *
         * <p>But the fallback is not free, and that is why it announces: with no declared rates a
         * 90%-cache-hit model prices IDENTICALLY to a 0%-cache model, so the bandit's cost
         * component sees no difference on exactly the traffic where the difference is largest.
         * Declaring two rates buys two things — accurate billing, and a cost signal the router
         * currently cannot see. {@code CachePricingObserver} says so the first time it matters.
         */
        public BigDecimal cacheReadRate() {
            return cacheReadPer1k != null ? cacheReadPer1k : inputPer1k;
        }

        /** As {@link #cacheReadRate()}: undeclared prices at input. A real cache write costs MORE
         *  than input, so this fallback UNDERSTATES a write — the announcement covers both. */
        public BigDecimal cacheWriteRate() {
            return cacheWritePer1k != null ? cacheWritePer1k : inputPer1k;
        }

        /** Whether either cache rate was actually declared, which is what the observer reports on. */
        public boolean hasDeclaredCacheRates() {
            return cacheReadPer1k != null || cacheWritePer1k != null;
        }

        /** Pre-V11 shape (yaml seed + existing tests): ACTIVE lifecycle, vector parsed from the
         *  legacy capabilities map, family/successor absent. */
        public ModelEntry(String provider, String modelId, BigDecimal inputPer1k,
                          BigDecimal outputPer1k, Integer contextWindow, Integer maxOutput,
                          Map<String, Object> capabilities, String fallbackModel,
                          Instant deprecatedAt, List<String> tags) {
            this(provider, modelId, inputPer1k, outputPer1k, contextWindow, maxOutput, capabilities,
                    fallbackModel, deprecatedAt, tags, Lifecycle.ACTIVE, null, null, null, null,
                    null, null);
        }

        /** The one-hop successor edge, or empty (REQ-REG-01: the LIFECYCLE edge, never fallback). */
        public java.util.Optional<String> successor() {
            return java.util.Optional.ofNullable(successorModel);
        }
    }

    /** One compiled routing pattern; {@code modelId} is null for yaml provider-level rules. */
    public record RoutingPattern(Pattern pattern, String provider, String modelId) { }

    /** Canonicalises an id-or-alias: alias → its model id; unknown ids pass through unchanged. */
    public String resolve(String idOrAlias) {
        if (idOrAlias == null) {
            return null;
        }
        return aliases.getOrDefault(idOrAlias, idOrAlias);
    }

    /** The entry for an id-or-alias, or null when the registry doesn't know the model. */
    public ModelEntry entry(String idOrAlias) {
        return models.get(resolve(idOrAlias));
    }

    public boolean isSeed() {
        return version == SEED_VERSION;
    }

    /** Whether the registry knows a price for this model (either rate set — an explicit 0 counts). */
    public boolean isPriced(String idOrAlias) {
        ModelEntry e = entry(idOrAlias);
        return e != null && (e.inputPer1k() != null || e.outputPer1k() != null);
    }

    /**
     * USD cost of a call — the {@code PricingProperties.cost} math, now reading the snapshot:
     * {@code (input×prompt + output×completion) / 1000}, scale 6 HALF_UP. Unknown or unpriced
     * models cost zero (usage still recorded; no budget impact).
     */
    public BigDecimal cost(String idOrAlias, int promptTokens, int completionTokens) {
        ModelEntry e = entry(idOrAlias);
        if (e == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal input = nz(e.inputPer1k()).multiply(BigDecimal.valueOf(promptTokens));
        BigDecimal output = nz(e.outputPer1k()).multiply(BigDecimal.valueOf(completionTokens));
        return input.add(output).divide(BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
    }

    /**
     * Cache-aware cost. The prompt side is priced in THREE bands rather than one, because a
     * provider bills a cached read at a fraction of input and a cache write at a premium.
     *
     * <p>Callers pass the components from {@code Usage}; they satisfy
     * {@code uncached + read + write == prompt_tokens} by construction, which is why this can price
     * them separately without double-counting. Undeclared rates fall back to input
     * ({@link ModelEntry#cacheReadRate()}), reproducing the previous arithmetic exactly.
     */
    public BigDecimal cost(String idOrAlias, int uncachedPromptTokens, int cacheReadTokens,
                           int cacheWriteTokens, int completionTokens) {
        ModelEntry e = entry(idOrAlias);
        if (e == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = nz(e.inputPer1k()).multiply(BigDecimal.valueOf(uncachedPromptTokens))
                .add(nz(e.cacheReadRate()).multiply(BigDecimal.valueOf(cacheReadTokens)))
                .add(nz(e.cacheWriteRate()).multiply(BigDecimal.valueOf(cacheWriteTokens)))
                .add(nz(e.outputPer1k()).multiply(BigDecimal.valueOf(completionTokens)));
        return total.divide(BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
