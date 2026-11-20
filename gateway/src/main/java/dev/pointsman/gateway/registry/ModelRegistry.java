package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.registry.admin.RegistryModel;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProvider;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.registry.admin.RegistryVersionRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * The data plane's ONLY window onto the model registry: an {@link AtomicReference} to the current
 * immutable {@link RegistrySnapshot}. {@link #snapshot()} is a pure memory read — no DB, no lock —
 * safe on every request under virtual threads. {@link #reload()} (boot, and each {@code
 * registry.changed} pub/sub message) reads Postgres ONCE, builds a fresh snapshot, and swaps it in
 * atomically.
 *
 * <h2>Fail-static</h2>
 * A reload that fails for ANY reason — database down, a row that no longer compiles (bad regex),
 * duplicate alias — keeps the last good snapshot and logs at ERROR. The hot path never goes down,
 * and the reference is never nulled, because stale-but-serving beats down. (Bad rows are the control
 * plane's job to prevent at write time; this is the defense when they slip through.)
 *
 * <h2>Cold boot</h2>
 * If the very first load fails (DB unreachable) or the registry has no enabled rows, the gateway
 * seeds from the yaml {@code *Properties} via {@link RegistrySeed} with a loud WARN — it always
 * serves something — and heals to DB truth on the first successful reload that finds rows.
 */
@Component
public class ModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);

    private final AtomicReference<RegistrySnapshot> current = new AtomicReference<>();
    private final java.util.List<Runnable> swapListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicBoolean yamlSupersededWarned =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final RegistryVersionRepository versions;
    private final RegistrySeed seed;
    /** Arc G: sibling outbound keys. OPTIONAL so every fixture that predates provider pools
     *  constructs this registry unchanged and composes pools of exactly one. */
    private dev.pointsman.gateway.registry.admin.RegistryProviderCredentialRepository providerCredentials;

    /** G-8: rows whose capability JSONB failed to parse — loaded as CapabilityVector.NONE. */
    private final io.micrometer.core.instrument.Counter capabilityDrift;
    /** Review finding 8.4: reloads that kept the last good snapshot instead of swapping. Fail-static
     *  is the right posture and it was silent - a stale data plane looked healthy on every
     *  dashboard while every admin write returned 200 and reached nothing. The counter says how
     *  often; the gauge below says whether the LAST reload failed, for as long as that is true. */
    private final io.micrometer.core.instrument.Counter reloadFailures;
    private final MeterRegistry metrics;
    private final java.util.concurrent.atomic.AtomicInteger reloadStale =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 8.7: what each code adapter can honour, asked at build time so a row that already declares
     *  more is corrected on read. Setter-injected like the other optional collaborators. */
    private AdapterCapabilityDirectory adapterCapabilities = AdapterCapabilityDirectory.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAdapterCapabilities(AdapterCapabilityDirectory directory) {
        this.adapterCapabilities = directory;
    }

    /** Arc G: setter-injected like the other optional collaborators, so the pre-pool
     *  constructor stays the one every fixture calls. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviderCredentials(
            dev.pointsman.gateway.registry.admin.RegistryProviderCredentialRepository repo) {
        this.providerCredentials = repo;
    }

    public ModelRegistry(RegistryModelRepository models, RegistryProviderRepository providers,
                         RegistryVersionRepository versions, RegistrySeed seed, MeterRegistry metrics) {
        this.models = models;
        this.providers = providers;
        this.versions = versions;
        this.seed = seed;
        this.metrics = metrics;
        // Convergence as a dashboard fact: every instance exports the version it is serving.
        // -1 = yaml seed; -2 = not yet initialised (visible only during boot).
        Gauge.builder("gateway.registry.version", () -> {
                    RegistrySnapshot snap = current.get();
                    return snap == null ? -2 : snap.version();
                })
                .description("registry_version this instance's snapshot was built from (-1 = yaml seed)")
                .register(metrics);
        this.capabilityDrift = io.micrometer.core.instrument.Counter
                .builder("gateway.registry.capability_parse_failures")
                .description("model rows whose capability JSONB was unparseable — loaded as NONE "
                        + "(excluded from E(r) for any non-trivial requirement), fail-safe, never boot-blocking")
                .register(metrics);
        this.reloadFailures = io.micrometer.core.instrument.Counter
                .builder("gateway.registry.reload.failures")
                .description("registry reloads that kept the last good snapshot instead of swapping - "
                        + "the data plane is stale until one succeeds (see gateway.registry.reload.stale)")
                .register(metrics);
        Gauge.builder("gateway.registry.reload.stale", reloadStale::get)
                .description("1 while the most recent registry reload failed and the served snapshot "
                        + "is older than the control plane; 0 once a reload succeeds")
                .register(metrics);
    }

    /** The data-plane read: the current immutable snapshot. Pure memory — never a DB call. */
    public RegistrySnapshot snapshot() {
        return current.get();
    }

    /**
     * Runs after every snapshot change (seed set or reload swap). Listener failures are contained —
     * the swap itself already happened and must not be undone by an observer.
     */
    public void addSwapListener(Runnable listener) {
        swapListeners.add(listener);
    }

    private void notifySwapListeners() {
        for (Runnable listener : swapListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.warn("registry swap listener failed (ignored): {}", e.toString());
            }
        }
    }

    @PostConstruct
    public void initialLoad() {
        try {
            reload();
        } catch (RuntimeException firstLoadFailed) {
            // reload() only throws before ANY snapshot exists (fail-static covers every later call).
            log.warn("Model registry unavailable on first load — SEEDING the data plane from yaml "
                    + "(*Properties). The gateway serves the yaml catalog until a reload succeeds. "
                    + "Cause: {}", firstLoadFailed.toString());
            current.set(seed.build());
            notifySwapListeners();
        }
    }

    /**
     * One control-plane read → one atomic swap. Synchronized so overlapping pub/sub bursts can't
     * interleave their builds; the hot path ({@link #snapshot()}) is untouched by the lock.
     *
     * @throws RuntimeException only when no snapshot exists yet (first boot) — the caller seeds.
     *                          Once any snapshot is live, failures keep it and log at ERROR.
     */
    public synchronized void reload() {
        RegistrySnapshot fresh;
        try {
            List<RegistryModel> rows = models.findAllByEnabledTrue();
            if (rows.isEmpty()) {
                if (current.get() == null || current.get().isSeed()) {
                    log.warn("Model registry has no enabled rows — the data plane stays on the yaml "
                            + "seed (gateway.registry.version = -1). Add models via the registry "
                            + "admin API to take over from yaml.");
                    if (current.compareAndSet(null, seed.build())) {
                        notifySwapListeners();
                    }
                } else {
                    // Rows existed before and are gone now: keep serving the last good snapshot —
                    // an accidental registry wipe must not un-route every model in flight.
                    log.error("Model registry reload found ZERO enabled rows (was version {}) — "
                            + "keeping the last good snapshot. If emptying the registry was "
                            + "intentional, restart to fall back to the yaml seed.",
                            current.get().version());
                    reloadFailures.increment();
                    reloadStale.set(1);
                }
                return;
            }
            long version = versions.currentVersion().orElse(0L);
            fresh = build(rows, providers.findAll(), version);
        } catch (RuntimeException reloadFailed) {
            RegistrySnapshot last = current.get();
            if (last == null) {
                throw reloadFailed;   // cold boot: nothing to stay static on — caller seeds from yaml
            }
            log.error("Model registry reload FAILED — keeping the last good snapshot (version {}). "
                    + "The hot path is unaffected; fix the registry and republish. Cause:",
                    last.version(), reloadFailed);
            reloadFailures.increment();
            reloadStale.set(1);
            return;
        }
        RegistrySnapshot previous = current.getAndSet(fresh);
        reloadStale.set(0);
        notifySwapListeners();
        log.info("Model registry snapshot swapped: version {} -> {} ({} models, {} aliases)",
                previous == null ? "none" : previous.version(), fresh.version(),
                fresh.models().size(), fresh.aliases().size());
        if (!fresh.isSeed() && seed.hasYamlModelConfig() && yamlSupersededWarned.compareAndSet(false, true)) {
            // One-time: the yaml model config still exists but the DB registry is now authoritative.
            log.warn("The DB model registry is authoritative (version {}) — yaml model/pricing/alias "
                    + "config is SEED-ONLY from here (used only on cold boot when the registry is "
                    + "unreachable or empty). Manage models via /admin/registry/models.", fresh.version());
        }
    }

    /** Strict build: a bad row (regex, duplicate alias/model, dangling FK) fails the reload → fail-static. */
    private RegistrySnapshot build(List<RegistryModel> rows, List<RegistryProvider> providerRows,
                                   long version) {
        Map<java.util.UUID, RegistryProvider> providersById = new HashMap<>();
        Map<String, RegistrySnapshot.ProviderEntry> providerEntries = new HashMap<>();
        // Arc G: one read for every sibling key, grouped by provider. The table is operator-sized
        // (a handful of rows per vendor), so a whole-table read per reload beats N queries and
        // matches how models and providers are already loaded.
        Map<java.util.UUID, java.util.List<dev.pointsman.gateway.registry.admin.RegistryProviderCredential>>
                siblingsByProvider = loadSiblings();
        for (RegistryProvider p : providerRows) {
            providersById.put(p.getId(), p);
            providerEntries.put(p.getName(), new RegistrySnapshot.ProviderEntry(
                    p.getName(), p.getAdapterType(), p.getBaseUrl(), p.getQuirks(), withoutReservedHeaders(p),
                    p.getTimeoutMs(), p.isEnabled(), p.getCredentialRef(),
                    credentialResolves(p.getCredentialRef()),
                    composePool(p, siblingsByProvider.getOrDefault(p.getId(), java.util.List.of()))));
        }

        Map<String, RegistrySnapshot.ModelEntry> byId = new HashMap<>();
        Map<String, String> aliasMap = new HashMap<>();

        for (RegistryModel row : rows) {
            RegistryProvider provider = providersById.get(row.getProviderId());
            if (provider == null) {
                // The V7 FK makes this impossible in Postgres; strict anyway (H2 create-drop has no FK).
                throw new IllegalStateException("model '" + row.getModelId()
                        + "' references provider id " + row.getProviderId() + " with no providers row");
            }
            // Capability parse is per-row fail-safe (G-8): a hopeless JSONB loads NONE + WARN +
            // drift count — the row stays serviceable for bare-text requests, is excluded from
            // E(r) for anything demanding, and the boot/reload NEVER fails over it.
            CapabilityVector vector;
            try {
                vector = CapabilityVector.parse(row.getCapabilities(),
                        row.getContextWindow(), row.getMaxOutput());
            } catch (RuntimeException unparseable) {
                log.warn("model '{}' capability JSONB unparseable — loading CapabilityVector.NONE "
                        + "(excluded from E(r) for non-trivial requirements). Fix via the registry "
                        + "admin API. Cause: {}", row.getModelId(), unparseable.toString());
                capabilityDrift.increment();
                vector = CapabilityVector.NONE;
            }
            vector = honouredByAdapter(provider, row.getModelId(), vector);
            java.util.Map<String, Object> capabilities = thinkingHonouredByAdapter(
                    provider, row.getModelId(), row.getCapabilities());
            capabilities = effortHonouredByAdapter(provider, row.getModelId(), capabilities);
            ContextOverflow overflow = null;
            if (row.getContextOverflow() != null && !row.getContextOverflow().isBlank()) {
                // the CHECK constraint on V49 already refused anything else at the door; a value
                // that still fails here is a hand-edited row, and REFUSE is the safe reading
                try {
                    overflow = ContextOverflow.valueOf(row.getContextOverflow().trim().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException unknown) {
                    log.warn("model '{}' declares context_overflow '{}', which is not REFUSE or "
                            + "TRUNCATE; reading it as REFUSE", row.getModelId(), row.getContextOverflow());
                }
            }
            RegistrySnapshot.ModelEntry entry = new RegistrySnapshot.ModelEntry(
                    provider.getName(), row.getModelId(), row.getInputPer1k(), row.getOutputPer1k(),
                    row.getContextWindow(), row.getMaxOutput(), capabilities,
                    row.getFallbackModel(), row.getDeprecatedAt(), row.getTags(),
                    row.getLifecycle(), row.getRetirementDate(), row.getSuccessorModel(),
                    row.getFamily(), vector, row.getCacheReadPer1k(), row.getCacheWritePer1k(),
                    row.getMaxInput(), overflow, row.getAcceptedResponseModels());
            if (byId.put(row.getModelId(), entry) != null) {
                throw new IllegalStateException("duplicate model_id across providers: '"
                        + row.getModelId() + "' — the registry requires globally unique model ids");
            }
            if (row.getAliases() != null) {
                for (String alias : row.getAliases()) {
                    String clash = aliasMap.put(alias, row.getModelId());
                    if (clash != null && !clash.equals(row.getModelId())) {
                        throw new IllegalStateException("alias '" + alias + "' maps to both '"
                                + clash + "' and '" + row.getModelId() + "'");
                    }
                }
            }
        }
        return new RegistrySnapshot(version, byId, aliasMap, seed.providerFallbacks(),
                providerEntries);
    }

    /**
     * Phase B3, the reader's half of the reserved dispatch header. The write door refuses
     * {@code X-Pointsman-Dispatch-Id} in {@code extra_headers}. A row stored before the name was reserved
     * keeps its other headers, and the reserved one is dropped here: counted, warned about, never sent. The
     * client hooks would overwrite it on the wire anyway; stripping keeps the snapshot and the wire in agreement.
     */
    private Map<String, Object> withoutReservedHeaders(RegistryProvider provider) {
        Map<String, Object> headers = provider.getExtraHeaders();
        String reserved = dev.pointsman.gateway.proxy.DispatchHeader.NAME;
        if (headers == null || headers.keySet().stream().noneMatch(k -> k.equalsIgnoreCase(reserved))) {
            return headers;
        }
        io.micrometer.core.instrument.Counter.builder("gateway.registry.reserved_header_stripped")
                .description("a registry row's extra_headers set a header the gateway sends itself; dropped at build "
                        + "(fix the row: remove the header)")
                .tag("provider", provider.getName())
                .tag("header", reserved.toLowerCase(java.util.Locale.ROOT))
                .register(metrics)
                .increment();
        log.warn("provider '{}' sets extra_headers '{}', which the gateway sends itself on every provider request; "
                + "the row's value is IGNORED. Remove it from the row "
                + "(counted as gateway_registry_reserved_header_stripped_total).", provider.getName(), reserved);
        Map<String, Object> kept = new java.util.LinkedHashMap<>(headers);
        kept.keySet().removeIf(k -> k.equalsIgnoreCase(reserved));
        return Map.copyOf(kept);
    }

    /**
     * Review finding 8.7, the reader's half. A write-time refusal does nothing for a row that
     * already declares what its adapter cannot honour, and failing the boot would take a running
     * gateway down over a configuration that is dishonest rather than dangerous. So the declaration
     * is STRIPPED here, before the gates read it: they then refuse honestly with no-capable, and the
     * caller gets a correct refusal rather than a wrong answer. The WARN says what to do; the counter
     * is on the scrape as {@code gateway_registry_capability_stripped_total}. Gate 1 and Gate 2 are
     * untouched - they were always honouring the declaration; the defect was upstream of them.
     */
    private CapabilityVector honouredByAdapter(RegistryProvider provider, String modelId,
                                               CapabilityVector vector) {
        var adapter = adapterCapabilities.forAdapterType(provider.getAdapterType());
        if (adapter.isEmpty()) {
            return vector;   // a row-backed or unknown adapter type: the row is believed
        }
        var features = adapter.get().undeclarableFeatures(vector);
        var inputs = adapter.get().undeclarableInputModalities(vector);
        if (features.isEmpty() && inputs.isEmpty()) {
            return vector;
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        features.forEach(f -> names.add(f.name().toLowerCase(java.util.Locale.ROOT)));
        inputs.forEach(m -> names.add(m.name().toLowerCase(java.util.Locale.ROOT)));
        for (String name : names) {
            io.micrometer.core.instrument.Counter.builder("gateway.registry.capability_stripped")
                    .description("capabilities a registry row declared that its code-backed adapter "
                            + "cannot honour, stripped at build so the gates refuse instead of the "
                            + "adapter answering in prose (fix the row: remove the declaration, or "
                            + "serve the model through an openai_compatible provider row)")
                    .tag("provider", provider.getName())
                    .tag("capability", name)
                    .register(metrics)
                    .increment();
        }
        log.warn("model '{}' declares {} but the '{}' adapter does not carry them, so the declaration "
                + "is IGNORED: requests requiring them are now refused (no capable model) rather than "
                + "answered in prose. To fix: remove the declaration from the row, or serve the model "
                + "through an openai_compatible provider row, which carries the full mapping "
                + "(counted as gateway_registry_capability_stripped_total).",
                modelId, names, provider.getAdapterType());
        return vector.without(features, inputs);
    }

    /**
     * Campaign 71, the reader's half of the reasoning_effort contract (GenerationControls). A declaration the row's
     * adapter cannot carry (anything but openai_compatible), or a value outside the closed set, is STRIPPED before the
     * entry and its quality digest exist. The WARN names the fix; the 8.7 counter records it with
     * capability=reasoning_effort. Nothing ever serves a row as if it ran at an effort it does not send.
     */
    private java.util.Map<String, Object> effortHonouredByAdapter(RegistryProvider provider, String modelId,
                                                                java.util.Map<String, Object> capabilities) {
        if (capabilities == null || !capabilities.containsKey(GenerationControls.REASONING_EFFORT)) {
            return capabilities;
        }
        Object value = capabilities.get(GenerationControls.REASONING_EFFORT);
        boolean carried = GenerationControls.carriedBy(provider.getAdapterType());
        if (carried && GenerationControls.validEffort(value)) {
            return capabilities;
        }
        io.micrometer.core.instrument.Counter.builder("gateway.registry.capability_stripped")
                .description("capabilities a registry row declared that its code-backed adapter "
                        + "cannot honour, stripped at build so the gates refuse instead of the "
                        + "adapter answering in prose (fix the row: remove the declaration, or "
                        + "serve the model through an openai_compatible provider row)")
                .tag("provider", provider.getName())
                .tag("capability", GenerationControls.REASONING_EFFORT)
                .register(metrics)
                .increment();
        log.warn("model '{}' declares reasoning_effort {} but {}, so the declaration is IGNORED and the provider default "
                + "applies. To fix: remove it, or serve the model through an openai_compatible provider row with one of {} "
                + "(counted as gateway_registry_capability_stripped_total).", modelId, value,
                carried ? "the value is not one of the accepted efforts" : "the '" + provider.getAdapterType() + "' adapter does not carry it",
                GenerationControls.REASONING_EFFORTS);
        return GenerationControls.withoutEffort(capabilities);
    }

    /** A declared thinking mode must never become the provider default on a reload. */
    private java.util.Map<String, Object> thinkingHonouredByAdapter(RegistryProvider provider, String modelId,
                                                                    java.util.Map<String, Object> capabilities) {
        if (capabilities == null || !capabilities.containsKey(GenerationControls.THINKING_MODE)) {
            return capabilities;
        }
        if (!GenerationControls.carriedBy(provider.getAdapterType())
                || !GenerationControls.validThinkingMode(capabilities.get(GenerationControls.THINKING_MODE))
                || capabilities.containsKey(GenerationControls.REASONING_EFFORT)) {
            throw new IllegalStateException("model '" + modelId
                    + "' declares invalid or unsupported thinking_mode; registry reload refused");
        }
        return capabilities;
    }

    /** Every sibling key, grouped by provider. Empty when the repository is absent (a fixture
     *  that predates provider pools) - which composes pools of exactly one, today's behaviour. */
    private Map<java.util.UUID, java.util.List<dev.pointsman.gateway.registry.admin.RegistryProviderCredential>>
            loadSiblings() {
        if (providerCredentials == null) {
            return Map.of();
        }
        return providerCredentials.findAll().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        dev.pointsman.gateway.registry.admin.RegistryProviderCredential::getProviderId));
    }

    /**
     * Arc G: the provider's outbound key pool, primary first.
     *
     * <p>The PRIMARY is composed from {@code providers.credential_ref} rather than read from
     * {@code provider_credentials}, because that column is still what the admin door, the config
     * import round-trip and the seed file write. Composing it here is what makes a provider with
     * no sibling rows yield exactly the pool it had before pools existed - identical by
     * construction, with no backfill to drift and no second copy of the same fact. It carries the
     * PROVIDER's id as its stable identity, since it has no row of its own to take one from.
     *
     * <p>A provider with no {@code credential_ref} at all (the three code-backed vendors, whose
     * key is a Spring AI property rather than a row) contributes NO primary member. That is
     * honest rather than convenient: a code-backed provider genuinely cannot express a pool, which
     * is the second instance of the filed finding that a code-backed provider cannot be quirked,
     * and the fix for both is the same registry-row migration.
     */
    private static java.util.List<RegistrySnapshot.ProviderCredential> composePool(
            RegistryProvider p,
            java.util.List<dev.pointsman.gateway.registry.admin.RegistryProviderCredential> siblings) {
        java.util.List<RegistrySnapshot.ProviderCredential> pool = new java.util.ArrayList<>();
        if (p.getCredentialRef() != null && !p.getCredentialRef().isBlank()) {
            pool.add(RegistrySnapshot.ProviderCredential.primary(
                    p.getId(), p.getCredentialRef(), credentialResolves(p.getCredentialRef()),
                    p.getCredentialTpmLimit()));
        }
        siblings.stream()
                // Deterministic order: selection must not depend on how the database felt about
                // returning rows, or a round-robin tiebreak would silently vary per reload.
                .sorted(java.util.Comparator.comparing(
                        dev.pointsman.gateway.registry.admin.RegistryProviderCredential::getLabel))
                .forEach(c -> pool.add(new RegistrySnapshot.ProviderCredential(
                        c.getId(), c.getLabel(), c.getCredentialRef(),
                        credentialResolves(c.getCredentialRef()), c.isEnabled(), c.getTpmLimit())));
        return java.util.List.copyOf(pool);
    }

    /** Whether an {@code env:NAME} credential reference resolves RIGHT NOW — presence only, never the value. */
    private static boolean credentialResolves(String credentialRef) {
        if (credentialRef == null || credentialRef.isBlank()) {
            return true;   // code-backed adapters own their credentials; nothing to check here
        }
        if (credentialRef.startsWith("env:")) {
            String value = System.getenv(credentialRef.substring(4));
            return value != null && !value.isBlank();
        }
        return false;      // unknown scheme = unresolvable (commit 4 validation rejects at write)
    }
}
