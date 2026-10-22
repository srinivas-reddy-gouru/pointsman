package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The registry's control plane. Every mutation follows one pipeline:
 * <b>validate → write Postgres + bump {@code registry_version} (same tx) → audit → after-commit
 * publish</b> — so a rolled-back write bumps nothing, audits nothing, publishes nothing, and a
 * committed one always reaches every instance's data plane.
 *
 * <h2>Validation is this plane's job</h2>
 * It replaces the boot-time fail-fast that yaml config had: a malformed {@code model_id}, an
 * unknown {@code provider_name} (must match a registered <em>code</em> provider this phase), a
 * dangling {@code fallback_model}, a non-compiling {@code routing_pattern}, a duplicate alias, and
 * — the LiteLLM staleness failure made structurally impossible — an {@code enabled=true} row with
 * <b>null</b> pricing while budget enforcement is on. Null means "nobody set it" and is rejected;
 * an explicit {@code 0} means "deliberately free" (local Ollama models) and is allowed: the
 * operator must SAY free, never default into it.
 */
@Service
public class RegistryAdminService {

    /** Permissive enough for real ids (dots, colons, slashes); no whitespace, no leading symbol. */
    /**
     * V49: the row says what the provider does with an over-ask. Refused at the door rather than
     * coerced, on the same reasoning as the quirk flags: a value the operator believes is active
     * while the gateway reads something else is worse than a rejected write. Null and blank are
     * "not declared", which the reader takes as REFUSE.
     */
    private static String normaliseOverflow(String declared) {
        if (declared == null || declared.isBlank()) {
            return null;
        }
        String upper = declared.trim().toUpperCase(java.util.Locale.ROOT);
        try {
            return dev.pointsman.gateway.registry.ContextOverflow.valueOf(upper).name();
        } catch (IllegalArgumentException unknown) {
            throw new dev.pointsman.gateway.tenancy.AdminException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "context_overflow must be 'REFUSE' or 'TRUNCATE' (or absent, which reads as "
                    + "REFUSE); got '" + declared + "'. TRUNCATE says the provider accepts an "
                    + "over-ask and stops at the window, which is what lets provider-compatible "
                    + "admission pass a request the gateway would otherwise refuse - so it is not "
                    + "a value to guess at.");
        }
    }

    private static final Pattern MODEL_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/\\-]{0,199}$");

    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final RegistryVersionRepository versions;
    private final AdminAuditor auditor;
    /** 8.7: what each code adapter can honour, asked at write time. Setter-injected so the many
     *  fixtures that build this service by hand stay as they are (they get "believe the row"). */
    private dev.pointsman.gateway.registry.AdapterCapabilityDirectory adapterCapabilities =
            dev.pointsman.gateway.registry.AdapterCapabilityDirectory.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAdapterCapabilities(dev.pointsman.gateway.registry.AdapterCapabilityDirectory directory) {
        this.adapterCapabilities = directory;
    }
    private final Optional<RegistryChangePublisher> publisher;   // absent when Redis is disabled
    private final Optional<dev.pointsman.gateway.registry.ModelRegistry> registry;   // local reload seam
    private final boolean budgetEnforcementOn;

    public RegistryAdminService(RegistryModelRepository models,
                                RegistryProviderRepository providers,
                                RegistryVersionRepository versions,
                                AdminAuditor auditor,
                                Optional<RegistryChangePublisher> publisher,
                                Optional<dev.pointsman.gateway.registry.ModelRegistry> registry,
                                @Value("${pointsman.auth.require-virtual-key:true}") boolean budgetEnforcementOn) {
        this.models = models;
        this.providers = providers;
        this.versions = versions;
        this.auditor = auditor;
        this.publisher = publisher;
        this.registry = registry;
        this.budgetEnforcementOn = budgetEnforcementOn;
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public RegistryPage<RegistryModelResponse> page(int page, int size, String search, boolean enabledOnly) {
        var request = RegistryPage.request(page, size, search);
        var result = models.browse(RegistryPage.query(search), enabledOnly, request);
        var names = new java.util.HashMap<UUID, String>();
        providers.findAllById(result.stream().map(RegistryModel::getProviderId).distinct().toList())
                .forEach(p -> names.put(p.getId(), p.getName()));
        var successorIds = result.stream().map(RegistryModel::getSuccessorModel)
                .filter(java.util.Objects::nonNull).distinct().toList();
        var successors = successorIds.isEmpty() ? List.<RegistryModel>of() : models.findByModelIdIn(successorIds);
        return new RegistryPage<>(result.stream().map(m -> RegistryModelResponse.of(m,
                names.get(m.getProviderId()), narrowingFor(m, successors))).toList(),
                result.getTotalElements(), page, size, Map.of());
    }

    @Transactional(readOnly = true)
    public RegistryModelResponse entry(UUID id) {
        var row = models.findById(id).orElseThrow(() -> AdminException.notFound("No model"));
        var provider = providers.findById(row.getProviderId()).orElseThrow(() -> AdminException.notFound("No provider"));
        var successors = row.getSuccessorModel() == null ? List.<RegistryModel>of() : models.findByModelIdIn(List.of(row.getSuccessorModel()));
        return RegistryModelResponse.of(row, provider.getName(), narrowingFor(row, successors));
    }

    @Transactional(readOnly = true)
    public List<String> availableIds(List<String> ids) {
        if (ids == null || ids.size() > 1000 || ids.stream().anyMatch(id -> id == null || id.length() > 255)) {
            throw dev.pointsman.gateway.tenancy.AdminException.badRequest("Provide at most 1000 model IDs, each at most 255 characters");
        }
        return ids.isEmpty() ? List.of() : models.availableIds(ids);
    }

    @Transactional(readOnly = true)
    public List<RegistryModelResponse> list() {
        Map<UUID, String> names = providerNames();
        List<RegistryModel> all = models.findAll();
        return all.stream()
                .map(m -> RegistryModelResponse.of(m, names.get(m.getProviderId()), narrowingFor(m, all)))
                .toList();
    }

    /**
     * N-2a: the successor-narrowing warnings for one row — non-empty only when the row is RETIRED
     * with a resolvable successor that fails to cover its claims. Derived (never stored) via the
     * single {@link SuccessorNarrowing} derivation, so the read view, the write response, and the
     * import plan all speak the identical warning for the same edge, regardless of which door
     * created it.
     */
    static List<String> narrowingFor(RegistryModel row, List<RegistryModel> all) {
        if (row.getLifecycle() != dev.pointsman.gateway.registry.Lifecycle.RETIRED
                || row.getSuccessorModel() == null) {
            return List.of();
        }
        RegistryModel successor = all.stream()
                .filter(m -> row.getSuccessorModel().equals(m.getModelId()))
                .findFirst().orElse(null);
        if (successor == null) {
            return List.of();   // dangling edge — REQ-REG-03/04's territory, not a capability fact
        }
        return dev.pointsman.gateway.registry.SuccessorNarrowing.derive(
                dev.pointsman.gateway.registry.CapabilityVector.parse(
                        row.getCapabilities(), row.getContextWindow(), row.getMaxOutput()),
                dev.pointsman.gateway.registry.CapabilityVector.parse(
                        successor.getCapabilities(), successor.getContextWindow(), successor.getMaxOutput()));
    }

    @Transactional
    public RegistryModelResponse create(RegistryModelRequest req) {
        RegistryProvider provider = validate(req, null);
        if (models.findByProviderIdAndModelId(provider.getId(), req.modelId()).isPresent()) {
            throw AdminException.conflict("model '" + req.modelId() + "' already exists for provider '"
                    + req.providerName() + "'");
        }
        RegistryModel row = apply(new RegistryModel(provider.getId(), req.modelId()), req);
        models.save(row);
        return mutated(row, provider, "registry.model.create");
    }

    @Transactional
    public RegistryModelResponse update(UUID id, RegistryModelRequest req) {
        RegistryModel row = models.findById(id)
                .orElseThrow(() -> AdminException.notFound("no registry model " + id));
        RegistryProvider provider = validate(req, row.getId());
        // REQ-REG-03: the lifecycle state machine is MONOTONIC (ACTIVE→LEGACY→DEPRECATED→RETIRED).
        // A request omitting lifecycle reads ACTIVE, so an update to a non-ACTIVE row must send
        // its lifecycle explicitly — the accidental un-retire is refused, loudly.
        if (!row.getLifecycle().canTransitionTo(req.effectiveLifecycle())) {
            throw AdminException.badRequest("lifecycle may not move backwards: '"
                    + row.getLifecycle() + "' → '" + req.effectiveLifecycle()
                    + "' (send the row's current or a later state; a retired model never un-retires)");
        }
        row.setProviderId(provider.getId());
        row.setModelId(req.modelId());
        apply(row, req);
        row.touch();
        models.save(row);
        return mutated(row, provider, "registry.model.update");
    }

    @Transactional
    public RegistryModelResponse edit(UUID id, RegistryModelEdit edit) {
        var row = models.findById(id).orElseThrow(() -> AdminException.notFound("no registry row " + id));
        edit.check(row.getRevision());
        var provider = providers.findById(row.getProviderId()).orElseThrow(() -> AdminException.notFound("no provider"));
        return update(id, edit.merge(row, provider));
    }

    @Transactional
    public void delete(UUID id) {
        RegistryModel row = models.findById(id)
                .orElseThrow(() -> AdminException.notFound("no registry model " + id));
        RegistryProvider provider = providers.findById(row.getProviderId()).orElse(null);
        models.delete(row);
        mutated(row, provider, "registry.model.delete");
    }

    /** The shared tail of every mutation: bump (same tx) → audit (same tx) → after-commit local
     *  reload + publish. The LOCAL reload is unconditional: with Redis disabled there is no
     *  pub/sub loop-back, so without it an admin write would be invisible to this instance's
     *  data plane until restart (found by scripts/pipeline-smoke.sh — the registry twin of the
     *  identity-cache gap G-3). With Redis enabled the listener's later reload is a no-op swap. */
    private RegistryModelResponse mutated(RegistryModel row, RegistryProvider provider, String action) {
        models.flush();
        versions.bump();
        long version = versions.currentVersion().orElse(0L);
        String providerName = provider != null ? provider.getName() : null;
        auditor.record(action, "registry_model", row.getId(), detail(row, providerName, version));
        reloadLocalAfterCommit();
        publisher.ifPresent(p -> p.publishChanged(version));
        // N-2a: the write-response courtesy (D-S2-4 mirror) — same derivation as the read view.
        return RegistryModelResponse.of(row, providerName, narrowingFor(row, models.findAll()));
    }

    private void reloadLocalAfterCommit() {
        if (registry.isEmpty()) {
            return;   // bare unit fixtures
        }
        Runnable reload = () -> registry.get().reload();
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    reload.run();
                                }
                            });
        } else {
            reload.run();
        }
    }

    private Map<UUID, String> providerNames() {
        Map<UUID, String> names = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            names.put(p.getId(), p.getName());
        }
        return names;
    }

    // ── Validation — the write-time fail-fast ─────────────────────────────────

    /**
     * The validation CONTEXT: where provider names resolve and which "other" models exist.
     * The normal write path builds it from the DB; the import pipeline builds the post-apply
     * UNION (DB overlaid with the file's entries) so a plan validates "the state the DB would
     * be in after this file applies" — the only truthful reading for all-or-nothing.
     */
    record ModelValidationContext(java.util.function.Function<String, Optional<RegistryProvider>> providerByName,
                                  List<RegistryModel> otherModels,
                                  java.util.function.Function<String, Optional<dev.pointsman.gateway.registry.AdapterCapabilities>>
                                          adapterCapabilities) {
        /** The pre-8.7 shape: no adapter lookup, every declaration believed. Fixtures only. */
        ModelValidationContext(java.util.function.Function<String, Optional<RegistryProvider>> providerByName,
                               List<RegistryModel> otherModels) {
            this(providerByName, otherModels, type -> Optional.empty());
        }
    }

    /** @return the resolved provider row — every model must bind to an existing {@code providers} row. */
    private RegistryProvider validate(RegistryModelRequest req, UUID selfId) {
        List<RegistryModel> others = models.findAll().stream()
                .filter(m -> selfId == null || !Objects.equals(m.getId(), selfId))   // create: no self
                .toList();
        return validate(req, new ModelValidationContext(
                name -> name == null ? Optional.empty() : providers.findByName(name), others,
                adapterCapabilities.asLookup()),
                budgetEnforcementOn);
    }

    /** The context-parameterized core — identical rules for the write path and the import plan. */
    static RegistryProvider validate(RegistryModelRequest req, ModelValidationContext ctx,
                                     boolean budgetEnforcementOn) {
        validateContext(req);
        if (req.modelId() == null || !MODEL_ID.matcher(req.modelId()).matches()) {
            throw AdminException.badRequest("malformed model_id '" + req.modelId()
                    + "' - letters/digits then [A-Za-z0-9._:/-], max 200 chars");
        }
        RegistryProvider provider = ctx.providerByName().apply(req.providerName()).orElse(null);
        if (provider == null) {
            throw AdminException.badRequest("unknown provider_name '" + req.providerName()
                    + "' - must name an existing providers row (register the provider first)");
        }
        // routing_patterns is RETIRED (the dead-patterns finding): the door validated and
        // stored patterns nothing ran - requests resolve through Gate-1 to a registry id and
        // concreteRoute reads the row's provider column; the per-model pattern path went with
        // the routing-single-path hardening. An accepted control that does nothing is the
        // lying-controls class, so a write that SETS patterns is refused with the reason.
        // Null or empty passes (clients that never offered the field, and old callers sending
        // the empty default, stay unbroken). ONE chokepoint: the import door calls this same
        // validate, so a stale export carrying patterns gets the same refusal.
        if (req.routingPatterns() != null && !req.routingPatterns().isEmpty()) {
            throw AdminException.badRequest("routing_patterns is retired and no longer runs: "
                    + "requests resolve through the registry (model id -> the row's provider), "
                    + "never through name patterns. Remove the field from this write; for an old "
                    + "export file, delete the routing_patterns key.");
        }
        if (req.enabled() && budgetEnforcementOn
                && (req.inputPer1k() == null || req.outputPer1k() == null)) {
            throw AdminException.badRequest("enabled=true with null pricing while budget enforcement "
                    + "is on - a null-priced model silently bypasses budgets. Set explicit rates "
                    + "(0 for a deliberately free model).");
        }
        List<RegistryModel> others = ctx.otherModels();
        // Review finding 8.4: the table's constraint is (provider_id, model_id), but the READER
        // (ModelRegistry.build) requires globally unique model ids and throws on a duplicate. A
        // row that passed here under a second provider committed and returned 201 - and from that
        // moment every reload failed identically, keeping the last good snapshot, so price edits,
        // disables and onboardings all returned 200 and none reached routing until someone read
        // the ERROR line and deleted the row. The door refuses exactly what its reader refuses.
        // The same-provider duplicate keeps its own refusal in create() (and the constraint).
        for (RegistryModel other : others) {
            if (req.modelId().equals(other.getModelId())
                    && !provider.getId().equals(other.getProviderId())) {
                throw AdminException.conflict("model_id '" + req.modelId() + "' already exists under "
                        + "another provider (id " + other.getProviderId() + ") - the registry requires "
                        + "globally unique model ids: its reader refuses to build a snapshot containing "
                        + "a duplicate, so the write is refused here instead of poisoning every reload");
            }
        }
        if (req.fallbackModel() != null) {
            if (req.fallbackModel().equals(req.modelId())) {
                throw AdminException.badRequest("fallback_model must not reference the model itself");
            }
            boolean resolves = others.stream().anyMatch(
                    m -> m.isEnabled() && m.getModelId().equals(req.fallbackModel()));
            if (!resolves) {
                throw AdminException.badRequest("fallback_model '" + req.fallbackModel()
                        + "' resolves to nothing - it must name an existing ENABLED registry model");
            }
        }
        validateCapabilities(req.capabilities());
        if (req.capabilities() != null
                && req.capabilities().containsKey(dev.pointsman.gateway.registry.GenerationControls.THINKING_MODE)) {
            if (req.capabilities().containsKey(dev.pointsman.gateway.registry.GenerationControls.REASONING_EFFORT)) {
                throw AdminException.badRequest("thinking_mode and reasoning_effort cannot coexist on one model row");
            }
            if (!dev.pointsman.gateway.registry.GenerationControls.carriedBy(provider.getAdapterType())) {
                throw AdminException.badRequest("model '" + req.modelId() + "' declares thinking_mode but the '"
                        + provider.getAdapterType() + "' adapter cannot carry it");
            }
        }
        if (req.capabilities() != null
                && req.capabilities().containsKey(dev.pointsman.gateway.registry.GenerationControls.REASONING_EFFORT)
                && !dev.pointsman.gateway.registry.GenerationControls.carriedBy(provider.getAdapterType())) {
            throw AdminException.badRequest("model '" + req.modelId() + "' declares reasoning_effort but the '"
                    + provider.getAdapterType() + "' adapter does not carry it: it would be silently ignored. "
                    + "Serve the model through an openai_compatible provider row, or remove the declaration.");
        }
        // Review finding 8.7: a row for a code-backed provider cannot declare a feature its adapter
        // does not have. The vocabulary is the ADAPTER's own declaration (LlmProvider.capabilities,
        // read through the directory), never a list typed here: a claude row declaring tools used to
        // clear both capability gates and the Anthropic adapter answered in prose. The gates were
        // honouring a false declaration; this is where the declaration is refused. Same chokepoint
        // for the import plan. Rows that already exist are corrected by the reader (ModelRegistry).
        ctx.adapterCapabilities().apply(provider.getAdapterType()).ifPresent(adapter -> {
            dev.pointsman.gateway.registry.CapabilityVector declared =
                    dev.pointsman.gateway.registry.CapabilityVector.parse(
                            req.capabilities(), req.contextWindow(), req.maxOutput());
            var features = adapter.undeclarableFeatures(declared);
            var inputs = adapter.undeclarableInputModalities(declared);
            if (!features.isEmpty() || !inputs.isEmpty()) {
                java.util.List<String> names = new java.util.ArrayList<>();
                features.forEach(f -> names.add(f.name().toLowerCase(java.util.Locale.ROOT)));
                inputs.forEach(m -> names.add(m.name().toLowerCase(java.util.Locale.ROOT) + " input"));
                throw AdminException.badRequest("model '" + req.modelId() + "' declares " + names
                        + " but the '" + provider.getAdapterType() + "' adapter does not carry "
                        + (names.size() == 1 ? "it" : "them") + ": requests requiring "
                        + (names.size() == 1 ? "it" : "them") + " would be routed here and answered "
                        + "in prose. Remove the declaration (the model is then excluded from such "
                        + "requests and they route elsewhere or refuse honestly), or serve this model "
                        + "through an openai_compatible provider row, which carries the full mapping.");
            }
        });
        validateLifecycle(req, others);
        validateAcceptedResponseModels(req, others);
        if (req.aliases() != null) {
            Set<String> mine = req.aliases().stream().collect(Collectors.toSet());
            if (mine.size() != req.aliases().size()) {
                throw AdminException.badRequest("duplicate alias within the request");
            }
            if (mine.contains(req.modelId())) {
                throw AdminException.badRequest("an alias must not equal the model's own model_id");
            }
            for (RegistryModel other : others) {
                if (other.getModelId() != null && mine.contains(other.getModelId())) {
                    throw AdminException.badRequest("alias '" + other.getModelId()
                            + "' shadows an existing model_id");
                }
                if (other.getAliases() != null) {
                    for (String theirs : other.getAliases()) {
                        if (mine.contains(theirs)) {
                            throw AdminException.badRequest("alias '" + theirs + "' is already mapped to '"
                                    + other.getModelId() + "'");
                        }
                    }
                }
            }
        }
        return provider;
    }

    static RegistryModel apply(RegistryModel row, RegistryModelRequest req) {
        row.setAliases(req.aliases());
        row.setInputPer1k(req.inputPer1k());
        row.setOutputPer1k(req.outputPer1k());
        row.setContextWindow(req.contextWindow());
        row.setMaxOutput(req.maxOutput());
        row.setMaxInput(req.maxInput());
        row.setContextOverflow(normaliseOverflow(req.contextOverflow()));
        row.setCapabilities(req.capabilities());
        row.setFallbackModel(req.fallbackModel());
        row.setEnabled(req.enabled());
        row.setDeprecatedAt(req.deprecatedAt());
        row.setTags(req.tags());
        row.setLifecycle(req.effectiveLifecycle());
        row.setRetirementDate(req.retirementDate());
        row.setSuccessorModel(req.successorModel());
        row.setFamily(req.family());
        row.setCacheReadPer1k(req.cacheReadPer1k());
        row.setCacheWritePer1k(req.cacheWritePer1k());
        row.setAcceptedResponseModels(req.acceptedResponseModels());
        return row;
    }

    /** PF-AO-1: the accepted response ids are exact, bounded and never another model's identity. */
    static final java.util.regex.Pattern RESPONSE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._:/@+-]{1,96}");
    static final int MAX_ACCEPTED_RESPONSE_IDS = 16;

    private static void validateAcceptedResponseModels(RegistryModelRequest req, List<RegistryModel> others) {
        List<String> ids = req.acceptedResponseModels();
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (ids.size() > MAX_ACCEPTED_RESPONSE_IDS) {
            throw AdminException.badRequest("accepted_response_models lists " + ids.size() + " ids; at most "
                    + MAX_ACCEPTED_RESPONSE_IDS + " are accepted");
        }
        Set<String> seen = new java.util.HashSet<>();
        for (String id : ids) {
            if (id == null || !RESPONSE_ID.matcher(id).matches()) {
                throw AdminException.badRequest("accepted_response_models: each id is 1..96 characters of [A-Za-z0-9._:/@+-]"
                        + " and matched exactly (no prefixes or patterns)");
            }
            if (!seen.add(id)) {
                throw AdminException.badRequest("accepted_response_models: duplicate id '" + id + "'");
            }
            if (id.equals(req.modelId())) {
                throw AdminException.badRequest("accepted_response_models: model_id is always accepted; list only extra ids");
            }
        }
        for (RegistryModel other : others) {
            if (other.getModelId() != null && seen.contains(other.getModelId())) {
                throw AdminException.badRequest("accepted_response_models: '" + other.getModelId()
                        + "' is another model's model_id; a response naming it is never billed as this model");
            }
            if (other.getAliases() != null) {
                for (String alias : other.getAliases()) {
                    if (seen.contains(alias)) {
                        throw AdminException.badRequest("accepted_response_models: '" + alias + "' is an alias of '"
                                + other.getModelId() + "'");
                    }
                }
            }
        }
    }

    // ── V11 validation: the closed capability schema + the lifecycle contract ──

    /**
     * REQ-REG-02 — writes accept ONLY the versioned key set; unknown keys AND unknown values are
     * 400s naming the offender (a typo'd modality silently inert at runtime would be the LiteLLM
     * #9297 shape reborn). Read-side legacy keys ({@code vision}/{@code tools}/{@code modality})
     * are parse-time mappings for pre-V11 rows — new writes must author the closed schema.
     */
    private static void validateContext(RegistryModelRequest req) {
        if (req.contextWindow() != null && req.contextWindow() <= 0
                || req.maxInput() != null && req.maxInput() <= 0
                || req.maxOutput() != null && req.maxOutput() <= 0) {
            throw AdminException.badRequest("context_window, max_input and max_output must be positive when set");
        }
        if (req.maxInput() != null && req.contextWindow() != null
                && req.maxInput() > req.contextWindow()) {
            throw AdminException.badRequest("max_input must not exceed context_window");
        }
        normaliseOverflow(req.contextOverflow());
    }

    private static void validateCapabilities(Map<String, Object> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            return;   // absent = nothing claimed (conservative, D-REG-3)
        }
        for (Map.Entry<String, Object> entry : capabilities.entrySet()) {
            String key = entry.getKey();
            // Slice ② vocabulary addition (FLAGGED like SERVICE_TIERS): "tier" is a SCALAR
            // string — the fallback ladder's rung-3/4/5 attribute, previously legacy-read-only
            // and unauthorable through this API (found preparing the S16 smoke scenario).
            if ("token_encoding".equals(key)) {
                if (!(entry.getValue() instanceof String encoding)
                        || !java.util.Set.of("cl100k_base", "o200k_base").contains(encoding))
                    throw AdminException.badRequest("token_encoding must be cl100k_base or o200k_base");
                continue;
            }
            if ("tier".equals(key)) {
                if (!(entry.getValue() instanceof String)) {
                    throw AdminException.badRequest("capability 'tier' must be a string");
                }
                continue;
            }
            if (dev.pointsman.gateway.registry.GenerationControls.REASONING_EFFORT.equals(key)) {
                if (!dev.pointsman.gateway.registry.GenerationControls.validEffort(entry.getValue())) {
                    throw AdminException.badRequest("capability 'reasoning_effort' must be one of "
                            + new java.util.TreeSet<>(dev.pointsman.gateway.registry.GenerationControls.REASONING_EFFORTS)
                            + " (a model-row generation setting; see GenerationControls)");
                }
                continue;
            }
            if (dev.pointsman.gateway.registry.GenerationControls.THINKING_MODE.equals(key)) {
                if (!dev.pointsman.gateway.registry.GenerationControls.validThinkingMode(entry.getValue())) {
                    throw AdminException.badRequest("capability 'thinking_mode' must be enabled or disabled"
                            + " (a model-row generation setting; see GenerationControls)");
                }
                continue;
            }
            if (!dev.pointsman.gateway.registry.CapabilityVector.SCHEMA_V1_KEYS.contains(key)) {
                throw AdminException.badRequest("unknown capability key '" + key
                        + "' - schema v1 accepts only " + dev.pointsman.gateway.registry.CapabilityVector.SCHEMA_V1_KEYS
                        + " (+ the scalars 'tier', 'reasoning_effort', 'thinking_mode')");
            }
            if (!(entry.getValue() instanceof List<?> values)) {
                throw AdminException.badRequest("capability '" + key + "' must be an array");
            }
            for (Object value : values) {
                String s = String.valueOf(value).trim().toUpperCase(java.util.Locale.ROOT);
                try {
                    if (key.equals("features")) {
                        dev.pointsman.gateway.registry.CapabilityVector.Feature.valueOf(s);
                    } else {
                        dev.pointsman.gateway.registry.CapabilityVector.Modality.valueOf(s);
                    }
                } catch (IllegalArgumentException unknown) {
                    throw AdminException.badRequest("unknown capability value '" + value
                            + "' for key '" + key + "'");
                }
            }
        }
    }

    /** REQ-REG-03/04: RETIRED needs a successor or the explicit ack; DEPRECATED needs a
     *  retirement date; the successor edge must reference an existing NON-RETIRED model
     *  (kills dangling and chained successors at the source), never itself. */
    private static void validateLifecycle(RegistryModelRequest req, List<RegistryModel> others) {
        dev.pointsman.gateway.registry.Lifecycle lifecycle = req.effectiveLifecycle();
        if (lifecycle == dev.pointsman.gateway.registry.Lifecycle.DEPRECATED && req.retirementDate() == null) {
            throw AdminException.badRequest("lifecycle=DEPRECATED requires retirement_date "
                    + "(it drives the countdown alerts)");
        }
        if (lifecycle == dev.pointsman.gateway.registry.Lifecycle.RETIRED
                && req.successorModel() == null && !req.noSuccessorAck()) {
            throw AdminException.badRequest("lifecycle=RETIRED requires successor_model or the "
                    + "explicit no_successor_ack=true (a retired name with no successor drops "
                    + "silently from every allow-list - say so deliberately)");
        }
        if (req.successorModel() != null) {
            if (req.successorModel().equals(req.modelId())) {
                throw AdminException.badRequest("successor_model must not reference the model itself");
            }
            RegistryModel successor = others.stream()
                    .filter(m -> req.successorModel().equals(m.getModelId()))
                    .findFirst().orElse(null);
            if (successor == null) {
                throw AdminException.badRequest("successor_model '" + req.successorModel()
                        + "' resolves to nothing - it must name an existing registry model");
            }
            if (successor.getLifecycle() == dev.pointsman.gateway.registry.Lifecycle.RETIRED) {
                throw AdminException.badRequest("successor_model '" + req.successorModel()
                        + "' is RETIRED - successors never chain (one hop, REQ-REG-01/04)");
            }
        }
    }

    private static Map<String, Object> detail(RegistryModel row, String providerName, long version) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("provider", providerName);
        d.put("model_id", row.getModelId());
        d.put("enabled", row.isEnabled());
        d.put("registry_version", version);
        return d;
    }
}
