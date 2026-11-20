package dev.pointsman.gateway.registry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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
        Map<String, String> providerFallbacks,
        Map<String, ProviderEntry> providers) {

    /** Marks a yaml-seeded snapshot (DB unreachable or registry empty). */
    public static final long SEED_VERSION = -1L;

    public RegistrySnapshot {
        models = Map.copyOf(models);
        aliases = Map.copyOf(aliases);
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
            boolean credentialPresent,
            java.util.List<ProviderCredential> providerCredentials) {

        /** Pre-Arc-G shape: one credential, composed into a pool of one. Every call site that
         *  predates provider pools keeps working and keeps meaning exactly what it meant. */
        public ProviderEntry(String name, String adapterType, String baseUrl,
                             Map<String, Object> quirks, Map<String, Object> extraHeaders,
                             Integer timeoutMs, boolean enabled, String credentialRef,
                             boolean credentialPresent) {
            this(name, adapterType, baseUrl, quirks, extraHeaders, timeoutMs, enabled,
                    credentialRef, credentialPresent,
                    java.util.List.of(ProviderCredential.primary(null, credentialRef, credentialPresent)));
        }

        public ProviderEntry {
            quirks = quirks == null ? Map.of() : Map.copyOf(quirks);
            extraHeaders = extraHeaders == null ? Map.of() : Map.copyOf(extraHeaders);
            providerCredentials = providerCredentials == null
                    ? java.util.List.of() : java.util.List.copyOf(providerCredentials);
        }

        /** The pool members that could actually serve a call right now: enabled, and with their
         *  {@code env:NAME} present. An empty result means this provider has no usable key - the
         *  same condition that makes {@code credentialPresent} false today, generalised. */
        public java.util.List<ProviderCredential> livePoolMembers() {
            return providerCredentials.stream()
                    .filter(c -> c.enabled() && c.present())
                    .toList();
        }
    }

    /**
     * One OUTBOUND provider key inside a provider's pool (Arc G).
     *
     * <p><b>Underneath the arm, never part of it.</b> An arm is {@code provider:model} and the
     * bandit's posterior is a belief about what that MODEL does to answers; two keys on the same
     * account return identical completions and differ only in how much traffic they will accept.
     * That is capacity, and capacity is already exempt from the reward at one chokepoint
     * ({@code ProviderCallOutcome.penalizesArm}: RateLimited and ProviderBillingExhausted among
     * them). Nothing that selects between these members may reach the reward.
     *
     * @param id      STABLE identity for logs, metrics tags and cost attribution. For the primary
     *                this is the provider's own row id, because the primary has no row of its own
     *                yet; for a sibling it is that row's id. Never the secret, and never the label,
     *                which an operator may rename while historical rows must keep their referent.
     * @param label   operator-facing name, unique within the provider
     * @param ref     {@code env:NAME} - a reference, resolved through the same chain as the
     *                primary's, never a secret
     * @param present whether {@code ref} resolved when this snapshot was built
     * @param enabled whether the operator has this member switched on
     * @param tpmLimit this KEY's own outbound tokens-per-minute ceiling (Arc G phase 4), or null
     *                when the operator declared none - which is INFINITE headroom, not zero, the
     *                same ruling {@code ProviderHealthRegistry.tpmHeadroom} makes for a provider
     *                with no configured limit. Independent of {@code routing.provider-limits},
     *                which is a provider TOTAL: two keys on two accounts have two ceilings and
     *                neither is half of anything.
     */
    public record ProviderCredential(java.util.UUID id, String label, String ref,
                                     boolean present, boolean enabled, Long tpmLimit) {

        /** The label the primary always carries, so a pool of one reads the same everywhere. */
        public static final String PRIMARY_LABEL = "primary";

        /** The pre-phase-4 shape: a member with no declared ceiling. Kept so that every call site
         *  written before the column existed still says exactly what it meant - no limit. */
        public ProviderCredential(java.util.UUID id, String label, String ref,
                                  boolean present, boolean enabled) {
            this(id, label, ref, present, enabled, null);
        }

        /** The member composed from {@code providers.credential_ref} - the key every provider
         *  already had before pools existed. */
        public static ProviderCredential primary(java.util.UUID providerId, String ref,
                                                 boolean present) {
            return primary(providerId, ref, present, null);
        }

        /** The primary WITH its ceiling, from {@code providers.credential_tpm_limit}. The primary
         *  has to be able to declare one or the pool is asymmetric in a way an operator cannot
         *  see: a member that can never be full is a member that silently absorbs everything its
         *  siblings refuse. */
        public static ProviderCredential primary(java.util.UUID providerId, String ref,
                                                 boolean present, Long tpmLimit) {
            return new ProviderCredential(providerId, PRIMARY_LABEL, ref, present, true, tpmLimit);
        }

        /** True for the member that came from the providers row rather than its own. */
        public boolean isPrimary() {
            return PRIMARY_LABEL.equals(label);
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
            BigDecimal cacheWritePer1k,

            /** A separate input ceiling below the shared window, where the provider publishes one
             *  (V49). NULL means none is KNOWN, never that none exists, and it is deliberately not
             *  derived from {@code contextWindow - maxOutput}: most models publish no such ceiling
             *  and deriving one would invent a limit for every one of them. */
            Integer maxInput,

            /** What the PROVIDER does when input plus requested output exceeds the shared window
             *  (V49). Declared on the row rather than inferred from the adapter, because the same
             *  adapter serves models of both kinds. NULL reads as {@link ContextOverflow#REFUSE},
             *  the assumption that cannot admit something the provider will reject. */
            ContextOverflow contextOverflow,

            /** PF-AO-1 (V68): the EXTRA exact native response ids this deployment accepts as its serving identity
             *  (a documented alias or dated snapshot), besides {@code modelId}, which is always accepted. Empty = only
             *  {@code modelId}. Never a prefix or a pattern; not part of the generation identity or the quality digest
             *  (it changes neither what is sent nor what is generated). The separate RegistryTrustDigest partitions
             *  response cache and shared work when this policy changes. */
            List<String> acceptedResponseModels) {

        public ModelEntry {
            capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
            acceptedResponseModels = acceptedResponseModels == null ? List.of() : List.copyOf(acceptedResponseModels);
            tags = tags == null ? List.of() : List.copyOf(tags);
            lifecycle = lifecycle == null ? Lifecycle.ACTIVE : lifecycle;
            capabilityVector = capabilityVector == null
                    ? CapabilityVector.parse(capabilities, contextWindow, maxOutput)
                    : capabilityVector;
            contextOverflow = contextOverflow == null ? ContextOverflow.REFUSE : contextOverflow;
        }

        /** The pre-V68 shape: no extra accepted response ids (the canonical id alone is accepted). */
        public ModelEntry(String provider, String modelId, BigDecimal inputPer1k,
                          BigDecimal outputPer1k, Integer contextWindow, Integer maxOutput,
                          Map<String, Object> capabilities, String fallbackModel,
                          Instant deprecatedAt, List<String> tags, Lifecycle lifecycle,
                          Instant retirementDate, String successorModel, String family,
                          CapabilityVector capabilityVector, BigDecimal cacheReadPer1k,
                          BigDecimal cacheWritePer1k, Integer maxInput, ContextOverflow contextOverflow) {
            this(provider, modelId, inputPer1k, outputPer1k, contextWindow, maxOutput, capabilities,
                    fallbackModel, deprecatedAt, tags, lifecycle, retirementDate, successorModel,
                    family, capabilityVector, cacheReadPer1k, cacheWritePer1k, maxInput, contextOverflow, List.of());
        }

        /** PF-AO-1: every native response id this deployment accepts - its canonical id and the declared extras. */
        public java.util.Set<String> acceptedResponseIds() {
            java.util.Set<String> ids = new java.util.LinkedHashSet<>();
            ids.add(modelId);
            ids.addAll(acceptedResponseModels);
            return java.util.Collections.unmodifiableSet(ids);
        }

        /** The largest input this model will accept: its own ceiling when it declares one, else
         *  the shared window. Null only when the window is unknown too. */
        public Integer effectiveMaxInput() {
            return maxInput != null ? maxInput : contextWindow;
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
                    family, capabilityVector, null, null, null, null);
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

        /** Pre-V49 shape: no separate input ceiling, and the provider is assumed to REFUSE an
         *  over-ask rather than truncate. Every caller that predates the context-semantics
         *  change, the yaml seed and the fixtures included. */
        public ModelEntry(String provider, String modelId, BigDecimal inputPer1k,
                          BigDecimal outputPer1k, Integer contextWindow, Integer maxOutput,
                          Map<String, Object> capabilities, String fallbackModel,
                          Instant deprecatedAt, List<String> tags, Lifecycle lifecycle,
                          Instant retirementDate, String successorModel, String family,
                          CapabilityVector capabilityVector, BigDecimal cacheReadPer1k,
                          BigDecimal cacheWritePer1k) {
            this(provider, modelId, inputPer1k, outputPer1k, contextWindow, maxOutput, capabilities,
                    fallbackModel, deprecatedAt, tags, lifecycle, retirementDate, successorModel,
                    family, capabilityVector, cacheReadPer1k, cacheWritePer1k, null, null);
        }

        /** Pre-V11 shape (yaml seed + existing tests): ACTIVE lifecycle, vector parsed from the
         *  legacy capabilities map, family/successor absent. */
        public ModelEntry(String provider, String modelId, BigDecimal inputPer1k,
                          BigDecimal outputPer1k, Integer contextWindow, Integer maxOutput,
                          Map<String, Object> capabilities, String fallbackModel,
                          Instant deprecatedAt, List<String> tags) {
            this(provider, modelId, inputPer1k, outputPer1k, contextWindow, maxOutput, capabilities,
                    fallbackModel, deprecatedAt, tags, Lifecycle.ACTIVE, null, null, null, null,
                    null, null, null, null);
        }

        /** The one-hop successor edge, or empty (REQ-REG-01: the LIFECYCLE edge, never fallback). */
        public java.util.Optional<String> successor() {
            return java.util.Optional.ofNullable(successorModel);
        }
    }

    /** One compiled routing pattern; {@code modelId} is null for yaml provider-level rules. */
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
