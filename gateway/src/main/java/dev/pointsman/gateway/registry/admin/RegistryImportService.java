package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * THE import pipeline (docs/project/design/config-import-design.md) — one mechanism, three doors (boot seed,
 * UI upload, API/CI). Config is INPUT, the DB is TRUTH: this pipeline is the only place a file
 * becomes rows, and it never runs continuously (no sync, no drift — the LiteLLM #11623 class
 * is structurally absent).
 *
 * <p><b>plan → apply.</b> {@link #plan} runs the SAME validators as the write path
 * ({@link RegistryAdminService#validate} / {@link RegistryProviderAdminService#validate}) against
 * the <b>post-apply union</b> — the state the DB would be in after the file applies (providers
 * overlaid first, then models validated against provider-union + model-union keyed
 * {@code provider_name + model_id}). That's the only truthful semantics for all-or-nothing, and
 * it lets in-file {@code fallback_model}/{@code successor_model} references resolve naturally.
 *
 * <p><b>All-or-nothing apply (§5 ruling 1).</b> Any error entry rejects the whole file; a clean
 * plan applies in ONE transaction with ONE version bump, ONE audit event, one after-commit
 * reload + publish — a rolled-back import bumps nothing, audits nothing, publishes nothing.
 *
 * <p><b>Truthful as of plan time.</b> A concurrent write landing between plan and apply can
 * still surface a DB constraint conflict at apply; the transaction rolls back whole and the
 * conflict returns as an error — the all-or-nothing guarantee holds either way.
 *
 * <p>Secrets: {@code credential_ref} is a reference by grammar ({@code env:NAME}) in both
 * directions — values never enter or leave through this pipeline. {@code extra_headers} VALUES
 * likewise never leave it: the plan's diff and the export carry key names + change digest
 * ({@link HeaderRedaction}), and the redaction sentinel is refused on the way back in.
 */
@Service
public class RegistryImportService {

    /** The canonical document: the EXISTING wire DTOs, in a file. */
    public record ImportDocument(List<RegistryProviderRequest> providers,
                                 List<RegistryModelRequest> models) {
        public ImportDocument {
            providers = providers == null ? List.of() : providers;
            models = models == null ? List.of() : models;
        }
    }

    public enum Action { CREATE, UPDATE, UNCHANGED, ERROR }

    public record FieldChange(Object from, Object to) { }

    public record PlanEntry(String kind, String key, Action action,
                            Map<String, FieldChange> diff, String message, String suggestion,
                            /** N-2a: successor-narrowing warnings, visible in the plan BEFORE apply —
                             *  the same single derivation the read view and write response use.
                             *  Null when none (additive wire field; the C2 wizard render is N-2b). */
                            List<String> warnings) {
        static PlanEntry ok(String kind, String key, Action action, Map<String, FieldChange> diff) {
            return ok(kind, key, action, diff, null);
        }
        static PlanEntry ok(String kind, String key, Action action, Map<String, FieldChange> diff,
                            List<String> warnings) {
            return new PlanEntry(kind, key, action, diff == null || diff.isEmpty() ? null : diff, null, null,
                    warnings == null || warnings.isEmpty() ? null : warnings);
        }
        static PlanEntry error(String kind, String key, String message, String suggestion) {
            return new PlanEntry(kind, key, Action.ERROR, null, message, suggestion, null);
        }
    }

    public record ImportPlan(List<PlanEntry> entries, int creates, int updates, int unchanged, int errors) {
        static ImportPlan of(List<PlanEntry> entries) {
            int c = 0, u = 0, n = 0, e = 0;
            for (PlanEntry entry : entries) {
                switch (entry.action()) {
                    case CREATE -> c++;
                    case UPDATE -> u++;
                    case UNCHANGED -> n++;
                    case ERROR -> e++;
                }
            }
            return new ImportPlan(entries, c, u, n, e);
        }
    }

    /** {@code registryVersion}: the version the plan was computed against (dry-run / rejected
     *  apply) or the post-bump version (applied) — the operator's convergence fact, the same
     *  number the metrics gauge and the audit detail speak. */
    public record ImportResult(ImportPlan plan, boolean applied, long registryVersion) { }

    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final RegistryVersionRepository versions;
    private final AdminAuditor auditor;
    private final Optional<RegistryChangePublisher> publisher;
    private final Optional<dev.pointsman.gateway.registry.ModelRegistry> registry;
    private final boolean budgetEnforcementOn;
    /** Strict: unknown fields in a config file are errors, not silently-dropped typos. */
    private final ObjectMapper strict;

    /** 8.7: the same adapter declarations the write door reads (setter-injected, fixtures unchanged). */
    private dev.pointsman.gateway.registry.AdapterCapabilityDirectory adapterCapabilities =
            dev.pointsman.gateway.registry.AdapterCapabilityDirectory.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAdapterCapabilities(dev.pointsman.gateway.registry.AdapterCapabilityDirectory directory) {
        this.adapterCapabilities = directory;
    }

    public RegistryImportService(RegistryModelRepository models,
                                 RegistryProviderRepository providers,
                                 RegistryVersionRepository versions,
                                 AdminAuditor auditor,
                                 Optional<RegistryChangePublisher> publisher,
                                 Optional<dev.pointsman.gateway.registry.ModelRegistry> registry,
                                 ObjectMapper mapper,
                                 @org.springframework.beans.factory.annotation.Value("${pointsman.auth.require-virtual-key:true}")
                                 boolean budgetEnforcementOn) {
        this.models = models;
        this.providers = providers;
        this.versions = versions;
        this.auditor = auditor;
        this.publisher = publisher;
        this.registry = registry;
        this.budgetEnforcementOn = budgetEnforcementOn;
        this.strict = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
    }

    // ── parse: JSON or YAML, one strict shape ─────────────────────────────────

    /** {@code {…}} parses as JSON; anything else goes through snakeyaml → the same strict DTOs. */
    public ImportDocument parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw AdminException.badRequest("empty import document - expected {providers: [...], models: [...]}");
        }
        try {
            if (raw.stripLeading().startsWith("{")) {
                return strict.readValue(raw, ImportDocument.class);
            }
            Object tree = new org.yaml.snakeyaml.Yaml().load(raw);
            if (!(tree instanceof Map)) {
                throw AdminException.badRequest("import document must be a mapping with 'providers' and/or 'models'");
            }
            return strict.convertValue(tree, ImportDocument.class);
        } catch (AdminException e) {
            throw e;
        } catch (Exception e) {
            throw AdminException.badRequest("unparseable import document: " + rootMessage(e));
        }
    }

    // ── plan: two passes over the post-apply union ────────────────────────────

    @Transactional(readOnly = true)
    public ImportPlan plan(ImportDocument doc) {
        return planInternal(doc);
    }

    /** The version a dry-run's plan is computed against (plans are versioned facts). */
    @Transactional(readOnly = true)
    public long currentVersion() {
        return versions.currentVersion().orElse(0L);
    }

    private ImportPlan planInternal(ImportDocument doc) {
        List<PlanEntry> entries = new ArrayList<>();

        // pass 1 — providers: validate + overlay onto the DB's provider set
        Map<String, RegistryProvider> providerUnion = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            providerUnion.put(p.getName(), p);
        }
        Map<String, RegistryProviderRequest> providerPlans = new LinkedHashMap<>();
        for (RegistryProviderRequest req : doc.providers()) {
            String key = req.name() == null ? "(unnamed)" : req.name();
            try {
                RegistryProvider existing = req.name() == null ? null : providerUnion.get(req.name());
                if (existing != null && existing.getId() != null
                        && req.adapterType() != null && !req.adapterType().equals(existing.getAdapterType())) {
                    entries.add(PlanEntry.error("provider", key,
                            "adapter_type is immutable - a different adapter is a different provider",
                            "keep adapter_type '" + existing.getAdapterType() + "' or use a new provider name"));
                    continue;
                }
                RegistryProviderRequest effective = existing == null ? req
                        : new RegistryProviderRequest(existing.getName(), existing.getAdapterType(),
                                req.baseUrl(), req.credentialRef(), req.quirks(), req.extraHeaders(),
                                req.timeoutMs(), req.enabled());
                RegistryProviderAdminService.validate(effective);
                Map<String, FieldChange> diff = existing == null ? Map.of() : providerDiff(existing, effective);
                Action action = existing == null ? Action.CREATE
                        : diff.isEmpty() ? Action.UNCHANGED : Action.UPDATE;
                entries.add(PlanEntry.ok("provider", key, action, diff));
                // the union ghost: what this provider looks like post-apply
                RegistryProvider ghost = new RegistryProvider(effective.name(), effective.adapterType());
                RegistryProviderAdminService.apply(ghost, effective);
                providerUnion.put(effective.name(), existing == null ? ghost : overlayProvider(existing, effective));
                providerPlans.put(effective.name(), effective);
            } catch (AdminException bad) {
                entries.add(PlanEntry.error("provider", key, bad.getMessage(), suggestFor(bad.getMessage())));
            }
        }

        // pass 2 — models: validate against provider-union + model-union (post-apply view)
        Map<UUID, String> providerNamesById = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            providerNamesById.put(p.getId(), p.getName());
        }
        Map<String, RegistryModel> modelUnion = new LinkedHashMap<>();   // "provider/model_id" → post-apply row
        Map<String, RegistryModel> existingByKey = new LinkedHashMap<>();
        for (RegistryModel m : models.findAll()) {
            String pname = providerNamesById.get(m.getProviderId());
            String key = pname + "/" + m.getModelId();
            modelUnion.put(key, m);
            existingByKey.put(key, m);
        }
        // overlay the file's models as ghosts first (union = post-apply state for EVERY validation)
        record FileModel(String key, RegistryModelRequest req, RegistryModel existing) { }
        List<FileModel> fileModels = new ArrayList<>();
        for (RegistryModelRequest req : doc.models()) {
            String key = req.providerName() + "/" + req.modelId();
            RegistryModel existing = existingByKey.get(key);
            RegistryModel ghost = new RegistryModel(existing == null ? null : existing.getProviderId(),
                    req.modelId());
            try {
                RegistryAdminService.apply(ghost, req);
            } catch (RuntimeException ignored) {
                // a malformed entry still gets validated (and errored) below
            }
            modelUnion.put(key, ghost);
            fileModels.add(new FileModel(key, req, existing));
        }
        for (FileModel fm : fileModels) {
            try {
                List<RegistryModel> others = modelUnion.entrySet().stream()
                        .filter(e -> !e.getKey().equals(fm.key()))
                        .map(Map.Entry::getValue)
                        .toList();
                RegistryAdminService.validate(fm.req(), new RegistryAdminService.ModelValidationContext(
                        name -> Optional.ofNullable(name == null ? null : providerUnion.get(name)),
                        others, adapterCapabilities.asLookup()), budgetEnforcementOn);
                if (fm.existing() != null
                        && !fm.existing().getLifecycle().canTransitionTo(fm.req().effectiveLifecycle())) {
                    throw AdminException.badRequest("lifecycle may not move backwards: '"
                            + fm.existing().getLifecycle() + "' → '" + fm.req().effectiveLifecycle()
                            + "' (send the row's current or a later state; a retired model never un-retires)");
                }
                Map<String, FieldChange> diff = fm.existing() == null ? Map.of()
                        : modelDiff(fm.existing(), fm.req());
                Action action = fm.existing() == null ? Action.CREATE
                        : diff.isEmpty() ? Action.UNCHANGED : Action.UPDATE;
                // N-2a: derive against the POST-APPLY union (ghosts included), so a narrowing edge is
                // visible in the plan before the operator commits it — same derivation as every door.
                entries.add(PlanEntry.ok("model", fm.key(), action, diff,
                        RegistryAdminService.narrowingFor(modelUnion.get(fm.key()),
                                List.copyOf(modelUnion.values()))));
            } catch (AdminException bad) {
                entries.add(PlanEntry.error("model", fm.key(), bad.getMessage(), suggestFor(bad.getMessage())));
            }
        }
        return ImportPlan.of(entries);
    }

    // ── apply: one transaction, one bump, one audit, one publish ─────────────

    @Transactional
    public ImportResult apply(ImportDocument doc, String source) {
        ImportPlan plan = planInternal(doc);
        if (plan.errors() > 0) {
            // nothing was written — all-or-nothing; the version is the state the plan saw
            return new ImportResult(plan, false, versions.currentVersion().orElse(0L));
        }
        int created = 0;
        int updated = 0;
        Map<String, RegistryProvider> providerByName = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            providerByName.put(p.getName(), p);
        }
        for (RegistryProviderRequest req : doc.providers()) {
            RegistryProvider existing = providerByName.get(req.name());
            if (existing == null) {
                RegistryProvider row = new RegistryProvider(req.name(), req.adapterType());
                RegistryProviderAdminService.apply(row, req);
                providers.save(row);
                providerByName.put(row.getName(), row);
                created++;
            } else {
                RegistryProviderRequest effective = new RegistryProviderRequest(existing.getName(),
                        existing.getAdapterType(), req.baseUrl(), req.credentialRef(), req.quirks(),
                        req.extraHeaders(), req.timeoutMs(), req.enabled());
                if (!providerDiff(existing, effective).isEmpty()) {
                    RegistryProviderAdminService.apply(existing, effective);
                    existing.touch();
                    providers.save(existing);
                    updated++;
                }
            }
        }
        providers.flush();   // ids for freshly-created providers, before models bind to them
        for (RegistryModelRequest req : doc.models()) {
            RegistryProvider provider = providerByName.get(req.providerName());
            RegistryModel existing = models.findByProviderIdAndModelId(provider.getId(), req.modelId())
                    .orElse(null);
            if (existing == null) {
                RegistryModel row = new RegistryModel(provider.getId(), req.modelId());
                RegistryAdminService.apply(row, req);
                models.save(row);
                created++;
            } else if (!modelDiff(existing, req).isEmpty()) {
                RegistryAdminService.apply(existing, req);
                existing.touch();
                models.save(existing);
                updated++;
            }
        }
        // the shared mutation tail, batched: ONE bump, ONE audit event, one after-commit
        // reload + publish — a rolled-back import bumps/audits/publishes nothing.
        versions.bump();
        long version = versions.currentVersion().orElse(0L);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("created", created);
        detail.put("updated", updated);
        detail.put("source", source);
        detail.put("registry_version", version);
        auditor.record("registry.import", "registry", null, detail);
        reloadLocalAfterCommit();
        publisher.ifPresent(p -> p.publishChanged(version));
        return new ImportResult(plan, true, version);
    }

    // ── export: live rows → the canonical REQUEST shapes (round-trip by design) ──

    @Transactional(readOnly = true)
    public ImportDocument export() {
        List<RegistryProviderRequest> providerOut = providers.findAll().stream()
                // extra_headers values are REDACTED (ruled: redaction wins over round-trip — an
                // export is a file operators commit to git, and one that faithfully reproduces a
                // leaked secret is faithfully reproducing a bug). The sentinel sits where the
                // value would, so the document shows exactly what it omitted; validate() refuses
                // it on re-import (M-EXPORT-CARRIES-VALUES' target).
                .map(p -> new RegistryProviderRequest(p.getName(), p.getAdapterType(), p.getBaseUrl(),
                        p.getCredentialRef(), p.getQuirks(),
                        HeaderRedaction.redact(p.getExtraHeaders()), p.getTimeoutMs(),
                        p.isEnabled()))
                .toList();
        Map<UUID, String> names = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            names.put(p.getId(), p.getName());
        }
        List<RegistryModelRequest> modelOut = models.findAll().stream()
                .map(m -> new RegistryModelRequest(names.get(m.getProviderId()), m.getModelId(),
                        m.getAliases(), m.getInputPer1k(), m.getOutputPer1k(), m.getContextWindow(),
                        m.getMaxOutput(), m.getCapabilities(), m.getFallbackModel(),
                        null, m.isEnabled(), m.getDeprecatedAt(), m.getTags(),
                        m.getLifecycle(), m.getRetirementDate(), m.getSuccessorModel(), m.getFamily(),
                        // a RETIRED row without a successor can only re-import with the explicit ack
                        m.getLifecycle() == dev.pointsman.gateway.registry.Lifecycle.RETIRED
                                && m.getSuccessorModel() == null,
                        m.getCacheReadPer1k(), m.getCacheWritePer1k(),
                        // V49: the export is the import's round trip, so the context facts ride it
                        m.getMaxInput(), m.getContextOverflow(),
                        // V68: and so do the accepted response ids
                        m.getAcceptedResponseModels()))
                .toList();
        return new ImportDocument(providerOut, modelOut);
    }

    // ── diffs: normalized exactly like apply()'s setters, or the plan lies ───

    private Map<String, FieldChange> providerDiff(RegistryProvider row, RegistryProviderRequest req) {
        Map<String, FieldChange> diff = new LinkedHashMap<>();
        put(diff, "base_url", row.getBaseUrl(), req.baseUrl());
        put(diff, "credential_ref", row.getCredentialRef(), req.credentialRef());
        put(diff, "quirks", normalizeMap(row.getQuirks()), normalizeMap(req.quirks()));
        // Redacted at the chokepoint: the plan (and anything downstream of this diff) carries key
        // names + change digest, never a header value (M-PLAN-CARRIES-VALUES' target). Digest
        // equality doubles as the change test — stable across JSONB numeric type shifts.
        put(diff, "extra_headers", HeaderRedaction.redact(row.getExtraHeaders()),
                HeaderRedaction.redact(req.extraHeaders()));
        put(diff, "timeout_ms", row.getTimeoutMs(), req.timeoutMs());
        put(diff, "enabled", row.isEnabled(), req.enabled());
        return diff;
    }

    private Map<String, FieldChange> modelDiff(RegistryModel row, RegistryModelRequest req) {
        Map<String, FieldChange> diff = new LinkedHashMap<>();
        put(diff, "aliases", row.getAliases(), req.aliases());
        putDecimal(diff, "input_per1k", row.getInputPer1k(), req.inputPer1k());
        putDecimal(diff, "output_per1k", row.getOutputPer1k(), req.outputPer1k());
        put(diff, "context_window", row.getContextWindow(), req.contextWindow());
        put(diff, "max_output", row.getMaxOutput(), req.maxOutput());
        putJson(diff, "capabilities", row.getCapabilities(), req.capabilities());
        put(diff, "fallback_model", row.getFallbackModel(), req.fallbackModel());
        put(diff, "enabled", row.isEnabled(), req.enabled());
        put(diff, "deprecated_at", row.getDeprecatedAt(), req.deprecatedAt());
        put(diff, "tags", row.getTags(), req.tags());
        put(diff, "lifecycle", row.getLifecycle(), req.effectiveLifecycle());
        put(diff, "retirement_date", row.getRetirementDate(), req.retirementDate());
        put(diff, "successor_model", row.getSuccessorModel(), req.successorModel());
        put(diff, "family", row.getFamily(), req.family());
        // V49, and the two cache rates that were already missing here. Apply is gated on this
        // diff, so a field the diff cannot see is a field an import silently refuses to change
        // while reporting no change - the export carries them, so a round trip was half-wired.
        put(diff, "max_input", row.getMaxInput(), req.maxInput());
        put(diff, "context_overflow", row.getContextOverflow(), req.contextOverflow());
        putDecimal(diff, "cache_read_per1k", row.getCacheReadPer1k(), req.cacheReadPer1k());
        putDecimal(diff, "cache_write_per1k", row.getCacheWritePer1k(), req.cacheWritePer1k());
        // V68: an absent list is the empty list (the column default), so a round trip of an export never shows a change
        put(diff, "accepted_response_models", row.getAcceptedResponseModels(),
                req.acceptedResponseModels() == null ? List.of() : req.acceptedResponseModels());
        return diff;
    }

    private static void put(Map<String, FieldChange> diff, String field, Object from, Object to) {
        if (!Objects.equals(from, to)) {
            diff.put(field, new FieldChange(from, to));
        }
    }

    /** DB numerics come back re-scaled (0.005 → 0.00500000) — compare by value, never by scale. */
    private static void putDecimal(Map<String, FieldChange> diff, String field, BigDecimal from, BigDecimal to) {
        boolean equal = from == null ? to == null : to != null && from.compareTo(to) == 0;
        if (!equal) {
            diff.put(field, new FieldChange(from, to));
        }
    }

    /** JSONB round-trips shift numeric types (Integer↔Long) — compare as JSON trees. */
    private void putJson(Map<String, FieldChange> diff, String field, Object from, Object to) {
        JsonNode f = strict.valueToTree(normalizeMap(from == null ? null : (Map<?, ?>) from));
        JsonNode t = strict.valueToTree(normalizeMap(to == null ? null : (Map<?, ?>) to));
        if (!f.equals(t)) {
            diff.put(field, new FieldChange(from, to));
        }
    }

    /** apply() writes null maps as {} — the diff must see them as equal or the plan lies. */
    private static Map<?, ?> normalizeMap(Map<?, ?> m) {
        return m == null ? Map.of() : m;
    }

    private static RegistryProvider overlayProvider(RegistryProvider existing, RegistryProviderRequest req) {
        RegistryProvider ghost = new RegistryProvider(existing.getName(), existing.getAdapterType());
        RegistryProviderAdminService.apply(ghost, req);
        return ghost;
    }

    // ── the suggestion line (doc §3.4 — the playful-config pattern, bulk) ─────

    static String suggestFor(String message) {
        if (message == null) {
            return null;
        }
        if (message.contains("unknown provider_name")) {
            return "add a provider entry to this file, or create the provider first";
        }
        if (message.contains("lifecycle=DEPRECATED requires retirement_date")) {
            return "add retirement_date, or set lifecycle ACTIVE";
        }
        if (message.contains("lifecycle=RETIRED requires successor_model")) {
            return "add successor_model, or set no_successor_ack: true deliberately";
        }
        if (message.contains("credential-shaped")) {
            return "put the secret in an env var and point credential_ref at it (env:NAME)";
        }
        if (message.contains("redaction sentinel")) {
            return "re-enter the real header value: exports omit header values by design";
        }
        if (message.contains("unknown quirk")) {
            return "quirk keys are camelCase - check the closed set in the provider docs";
        }
        if (message.contains("credential_ref must be an env reference")) {
            return "use env:VAR_NAME - secrets never go in files";
        }
        if (message.contains("fallback_model")) {
            return "the fallback must name an ENABLED model in this file or the registry";
        }
        if (message.contains("enabled=true with null pricing")) {
            return "set input_per1k and output_per1k (0 for a deliberately free model)";
        }
        return null;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        return m == null ? cur.getClass().getSimpleName() : m.lines().findFirst().orElse(m);
    }

    private void reloadLocalAfterCommit() {
        if (registry.isEmpty()) {
            return;
        }
        Runnable reload = () -> registry.get().reload();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    reload.run();
                }
            });
        } else {
            reload.run();
        }
    }
}
