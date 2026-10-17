package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.proxy.ProviderProbe;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.registry.RegistryChangePublisher;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Providers as OPERATOR DATA (registry Phase 2 commit 4): the control plane for the
 * {@code providers} table, following the exact mutation pipeline the models plane established —
 * <b>validate → write + bump {@code registry_version} (same tx) → audit → after-commit publish on
 * the SAME {@code registry.changed} channel</b>. A provider change and a model change invalidate
 * the same snapshot, so they ride the same wire; every instance's reload rebuilds its snapshot and
 * its ChatModel-cache sweep closes stale clients.
 *
 * <h2>Write-time refusal</h2>
 * A row that the data plane would refuse at build time is refused HERE first: unknown adapter
 * types, malformed names, an {@code openai_compatible} row without a {@code base_url} or with a
 * non-{@code env:} credential scheme, unknown quirk keys/values ({@link QuirkSet#parse} — the same
 * closed set the adapter enforces), reserved extra headers. Defense in depth: the adapter still
 * re-checks at build.
 *
 * <h2>Probe is advisory — force-enable is just enable</h2>
 * {@link #probe} sends one 1-token request through the REAL adapter machinery and records the
 * outcome on the row ({@code probe_status}/{@code probe_at}; no version bump — probe fields are
 * not in the snapshot). Enabling never requires a passing probe: an operator who knows better than
 * the probe (retired probe model, flaky vendor status endpoint) just sets {@code enabled=true}.
 */
@Service
public class RegistryProviderAdminService {

    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Set<String> ADAPTER_TYPES =
            Set.of("openai_compatible", "openai", "anthropic", "ollama");
    /** Headers the gateway owns; a row must not fight the client construction for them. */
    private static final Set<String> RESERVED_HEADERS = Set.of("authorization", "content-type",
            "host",   // batch 55 (Q10.09): a row must not steer virtual-host routing on the streaming client
            dev.pointsman.gateway.proxy.DispatchHeader.NAME.toLowerCase(java.util.Locale.ROOT));   // Phase B3
    /**
     * Credential-SHAPED header names — a DIFFERENT ruling than {@link #RESERVED_HEADERS}, kept as
     * a separate set so each name's reason stays legible: reserved = collision avoidance (the
     * gateway owns the header), this = secret hygiene (a value under one of these names IS a
     * secret, and secrets never rest in the registry — {@code credential_ref} carries an env
     * POINTER instead, the same reason the credential grammar is {@code env:NAME}). Name-based,
     * so NOT a secret boundary: a secret under an unlisted name passes this check and is caught
     * only by the redaction layer ({@link HeaderRedaction}) on the surfaces that leave the write
     * path. The structural fix (env: indirection on header values) is filed for after the tools
     * arc.
     */
    private static final Set<String> CREDENTIAL_SHAPED_HEADERS = Set.of(
            "x-api-key",              // Anthropic's credential header
            "api-key",                // Azure OpenAI
            "x-goog-api-key",         // Google
            "x-auth-token",
            "x-access-token",
            "proxy-authorization",    // RFC 7235 credential
            "cookie");                // session credentials

    private final RegistryProviderRepository providers;
    private final RegistryModelRepository models;
    private final RegistryVersionRepository versions;
    private final AdminAuditor auditor;
    private final Optional<RegistryChangePublisher> publisher;
    private final Optional<dev.pointsman.gateway.registry.ModelRegistry> registry;   // local reload seam
    private final ProviderProbe probe;

    public RegistryProviderAdminService(RegistryProviderRepository providers,
                                        RegistryModelRepository models,
                                        RegistryVersionRepository versions,
                                        AdminAuditor auditor,
                                        Optional<RegistryChangePublisher> publisher,
                                        Optional<dev.pointsman.gateway.registry.ModelRegistry> registry,
                                        ProviderProbe probe) {
        this.providers = providers;
        this.models = models;
        this.versions = versions;
        this.auditor = auditor;
        this.publisher = publisher;
        this.registry = registry;
        this.probe = probe;
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public RegistryPage<RegistryProviderResponse> page(int page, int size, String search) {
        var result = providers.browse(RegistryPage.query(search), RegistryPage.request(page, size, search));
        var counts = new java.util.HashMap<String, Long>();
        var ids = result.stream().map(RegistryProvider::getId).toList();
        if (!ids.isEmpty()) {
            var byId = new java.util.HashMap<java.util.UUID, Long>();
            models.countForProviders(ids).forEach(c -> byId.put(c.getProviderId(), c.getTotal()));
            result.forEach(p -> counts.put(p.getName(), byId.getOrDefault(p.getId(), 0L)));
        }
        return new RegistryPage<>(result.stream().map(RegistryProviderResponse::of).toList(),
                result.getTotalElements(), page, size, counts);
    }

    @Transactional(readOnly = true)
    public RegistryProviderResponse entry(String name) {
        if (name == null || !NAME.matcher(name).matches()) throw AdminException.badRequest("Invalid provider name");
        return RegistryProviderResponse.of(providers.findByName(name).orElseThrow(() -> AdminException.notFound("No provider")));
    }

    @Transactional(readOnly = true)
    public List<RegistryProviderResponse> list() {
        return providers.findAll().stream().map(RegistryProviderResponse::of).toList();
    }

    @Transactional
    public RegistryProviderResponse create(RegistryProviderRequest req) {
        validate(req);
        if (providers.findByName(req.name()).isPresent()) {
            throw AdminException.conflict("provider '" + req.name() + "' already exists");
        }
        RegistryProvider row = new RegistryProvider(req.name(), req.adapterType());
        apply(row, req);
        providers.save(row);
        return mutated(row, "registry.provider.create");
    }

    @Transactional
    public RegistryProviderResponse update(UUID id, RegistryProviderRequest req) {
        RegistryProvider row = providers.findById(id)
                .orElseThrow(() -> AdminException.notFound("no provider " + id));
        // Name and adapter type are STRUCTURAL: models join by id, adapters key caches and
        // circuit breakers by name — changing either under live traffic is a rename in disguise.
        if (req.name() != null && !req.name().equals(row.getName())) {
            throw AdminException.badRequest("provider name is immutable - create a new provider "
                    + "and repoint its models instead");
        }
        if (req.adapterType() != null && !req.adapterType().equals(row.getAdapterType())) {
            throw AdminException.badRequest("adapter_type is immutable - a different adapter is a "
                    + "different provider");
        }
        validate(new RegistryProviderRequest(row.getName(), row.getAdapterType(), req.baseUrl(),
                req.credentialRef(), req.quirks(), req.extraHeaders(), req.timeoutMs(), req.enabled()));
        apply(row, req);
        row.touch();
        providers.save(row);
        return mutated(row, "registry.provider.update");
    }

    @Transactional
    public RegistryProviderResponse edit(UUID id, RegistryProviderEdit edit) {
        var row = providers.findById(id).orElseThrow(() -> AdminException.notFound("no registry row " + id));
        edit.check(row.getRevision());
        return update(id, edit.merge(row));
    }

    @Transactional
    public void delete(UUID id) {
        RegistryProvider row = providers.findById(id)
                .orElseThrow(() -> AdminException.notFound("no provider " + id));
        if (!"openai_compatible".equals(row.getAdapterType())) {
            throw AdminException.conflict("provider '" + row.getName() + "' is code-backed ("
                    + row.getAdapterType() + ") - structural; disable it instead of deleting");
        }
        try {
            providers.delete(row);
            providers.flush();               // surface the FK inside this method, not at commit
        } catch (DataIntegrityViolationException boundModels) {
            throw AdminException.conflict("provider '" + row.getName() + "' still has bound models "
                    + "(ON DELETE RESTRICT) - delete or repoint them first");
        }
        mutated(row, "registry.provider.delete");
    }

    /**
     * The 1-token probe: same cache, same credential resolution, same quirks as real traffic.
     * {@code modelOverride} may name the model to probe with; otherwise the provider's first
     * enabled bound model is used.
     */
    @Transactional
    public RegistryProviderResponse probe(UUID id, String modelOverride) {
        RegistryProvider row = providers.findById(id)
                .orElseThrow(() -> AdminException.notFound("no provider " + id));
        if (!"openai_compatible".equals(row.getAdapterType())) {
            throw AdminException.badRequest("probe supports openai_compatible providers - "
                    + "code-backed adapters have their own health signals");
        }
        String modelId = modelOverride != null && !modelOverride.isBlank() ? modelOverride
                : models.findAll().stream()
                        .filter(m -> row.getId().equals(m.getProviderId()) && m.isEnabled())
                        .map(RegistryModel::getModelId)
                        .findFirst()
                        .orElseThrow(() -> AdminException.badRequest("provider '" + row.getName()
                                + "' has no enabled bound model - bind one or pass ?model="));

        String failure = probe.probe(entryOf(row), modelId);
        row.setProbeStatus(failure == null ? "ok" : "failed: " + failure);
        row.setProbeAt(Instant.now());
        row.touch();
        providers.save(row);
        providers.flush();
        // No bump/publish: probe fields are operator telemetry, not snapshot data.
        auditor.record("registry.provider.probe", "registry_provider", row.getId(),
                Map.of("provider", row.getName(), "model", modelId,
                        "result", row.getProbeStatus()));
        return RegistryProviderResponse.of(row);
    }

    /** The shared mutation tail: bump (same tx) → audit (same tx) → after-commit local reload +
     *  publish. Local reload is unconditional — with Redis off there is no pub/sub loop-back and
     *  the write would be invisible to this instance until restart (the registry twin of gap
     *  G-3, found by scripts/pipeline-smoke.sh). */
    private RegistryProviderResponse mutated(RegistryProvider row, String action) {
        providers.flush();
        versions.bump();
        long version = versions.currentVersion().orElse(0L);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("provider", row.getName());
        detail.put("adapter_type", row.getAdapterType());
        detail.put("enabled", row.isEnabled());
        detail.put("registry_version", version);
        auditor.record(action, "registry_provider", row.getId(), detail);
        reloadLocalAfterCommit();
        publisher.ifPresent(p -> p.publishChanged(version));
        return RegistryProviderResponse.of(row);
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

    // ── Validation — refuse at write what the adapter would refuse at build ──

    /** Pure (no instance state) — the import pipeline calls it verbatim for file entries. */
    static void validate(RegistryProviderRequest req) {
        if (req.name() == null || !NAME.matcher(req.name()).matches()) {
            throw AdminException.badRequest("malformed provider name '" + req.name()
                    + "' - lowercase letters/digits then [a-z0-9_-], max 64 chars");
        }
        if (req.adapterType() == null || !ADAPTER_TYPES.contains(req.adapterType())) {
            throw AdminException.badRequest("unknown adapter_type '" + req.adapterType()
                    + "' - allowed: " + ADAPTER_TYPES.stream().sorted().toList());
        }
        if ("openai_compatible".equals(req.adapterType())) {
            if (req.baseUrl() == null || !(req.baseUrl().startsWith("http://")
                    || req.baseUrl().startsWith("https://"))) {
                throw AdminException.badRequest("openai_compatible providers need a base_url "
                        + "(http[s]://…), got '" + req.baseUrl() + "'");
            }
            try {
                // Q10.09: where an admin-set destination may point (link-local/metadata refused; private only listed)
                dev.pointsman.gateway.registry.EgressPolicy.checkConfigurationIfActive(req.baseUrl());
            } catch (dev.pointsman.gateway.registry.EgressPolicy.DestinationRefused refused) {
                throw AdminException.badRequest(refused.getMessage());
            }
            if (req.credentialRef() == null || !req.credentialRef().matches("^env:[A-Za-z_][A-Za-z0-9_]*$")) {
                throw AdminException.badRequest("credential_ref must be an env reference "
                        + "(env:NAME) - secrets are never stored; got '" + req.credentialRef() + "'");
            }
        }
        try {
            QuirkSet.parse(req.quirks());          // the SAME closed set the adapter enforces
        } catch (IllegalStateException badQuirk) {
            throw AdminException.badRequest(badQuirk.getMessage());
        }
        if (req.extraHeaders() != null) {
            for (Map.Entry<String, Object> header : req.extraHeaders().entrySet()) {
                String lower = header.getKey().toLowerCase(Locale.ROOT);
                if (RESERVED_HEADERS.contains(lower)) {
                    String why = lower.equals("authorization") ? " (credential_ref carries the key)"
                            : lower.equals(dev.pointsman.gateway.proxy.DispatchHeader.NAME.toLowerCase(java.util.Locale.ROOT))
                                    ? " (it identifies each physical provider send)" : "";
                    throw AdminException.badRequest("extra_headers must not set '" + header.getKey()
                            + "' - the gateway owns it" + why);
                }
                if (CREDENTIAL_SHAPED_HEADERS.contains(lower)) {
                    throw AdminException.badRequest("extra_headers must not set '" + header.getKey()
                            + "': credential-shaped, so its value is a secret and secrets never "
                            + "rest in the registry; credential_ref (env:NAME) carries the key "
                            + "instead");
                }
                if (HeaderRedaction.isRedacted(header.getValue())) {
                    throw AdminException.badRequest("extra_headers value for '" + header.getKey()
                            + "' is a redaction sentinel: exports omit header values by design; "
                            + "re-enter the real value or drop the key");
                }
            }
        }
        if (req.timeoutMs() != null && (req.timeoutMs() < 1 || req.timeoutMs() > 300_000)) {
            throw AdminException.badRequest("timeout_ms must be 1..300000");
        }
    }

    static void apply(RegistryProvider row, RegistryProviderRequest req) {
        row.setBaseUrl(req.baseUrl());
        row.setCredentialRef(req.credentialRef());
        row.setQuirks(req.quirks() == null ? Map.of() : req.quirks());
        row.setExtraHeaders(req.extraHeaders() == null ? Map.of() : req.extraHeaders());
        row.setTimeoutMs(req.timeoutMs());
        row.setEnabled(req.enabled());
    }

    /** The row as the data plane would see it — what the probe builds the client from. */
    private static RegistrySnapshot.ProviderEntry entryOf(RegistryProvider row) {
        return new RegistrySnapshot.ProviderEntry(row.getName(), row.getAdapterType(),
                row.getBaseUrl(), row.getQuirks(), row.getExtraHeaders(), row.getTimeoutMs(),
                row.isEnabled(), row.getCredentialRef(),
                RegistryProviderResponse.credentialResolves(row.getCredentialRef()));
    }
}
