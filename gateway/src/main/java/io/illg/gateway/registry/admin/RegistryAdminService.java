package io.illg.gateway.registry.admin;

import io.illg.gateway.registry.RegistryChangePublisher;
import io.illg.gateway.tenancy.AdminAuditor;
import io.illg.gateway.tenancy.AdminException;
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
import java.util.regex.PatternSyntaxException;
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
    private static final Pattern MODEL_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/\\-]{0,199}$");

    private final RegistryModelRepository models;
    private final RegistryProviderRepository providers;
    private final RegistryVersionRepository versions;
    private final AdminAuditor auditor;
    private final Optional<RegistryChangePublisher> publisher;   // absent when Redis is disabled
    private final boolean budgetEnforcementOn;

    public RegistryAdminService(RegistryModelRepository models,
                                RegistryProviderRepository providers,
                                RegistryVersionRepository versions,
                                AdminAuditor auditor,
                                Optional<RegistryChangePublisher> publisher,
                                @Value("${illg.auth.require-virtual-key:true}") boolean budgetEnforcementOn) {
        this.models = models;
        this.providers = providers;
        this.versions = versions;
        this.auditor = auditor;
        this.publisher = publisher;
        this.budgetEnforcementOn = budgetEnforcementOn;
    }

    @Transactional(readOnly = true)
    public List<RegistryModelResponse> list() {
        Map<UUID, String> names = providerNames();
        return models.findAll().stream().map(m -> RegistryModelResponse.of(m, names)).toList();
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
        row.setProviderId(provider.getId());
        row.setModelId(req.modelId());
        apply(row, req);
        row.touch();
        models.save(row);
        return mutated(row, provider, "registry.model.update");
    }

    @Transactional
    public void delete(UUID id) {
        RegistryModel row = models.findById(id)
                .orElseThrow(() -> AdminException.notFound("no registry model " + id));
        RegistryProvider provider = providers.findById(row.getProviderId()).orElse(null);
        models.delete(row);
        mutated(row, provider, "registry.model.delete");
    }

    /** The shared tail of every mutation: bump (same tx) → audit (same tx) → after-commit publish. */
    private RegistryModelResponse mutated(RegistryModel row, RegistryProvider provider, String action) {
        versions.bump();
        long version = versions.currentVersion().orElse(0L);
        String providerName = provider != null ? provider.getName() : null;
        auditor.record(action, "registry_model", row.getId(), detail(row, providerName, version));
        publisher.ifPresent(p -> p.publishChanged(version));
        return RegistryModelResponse.of(row, providerName);
    }

    private Map<UUID, String> providerNames() {
        Map<UUID, String> names = new LinkedHashMap<>();
        for (RegistryProvider p : providers.findAll()) {
            names.put(p.getId(), p.getName());
        }
        return names;
    }

    // ── Validation — the write-time fail-fast ─────────────────────────────────

    /** @return the resolved provider row — every model must bind to an existing {@code providers} row. */
    private RegistryProvider validate(RegistryModelRequest req, UUID selfId) {
        if (req.modelId() == null || !MODEL_ID.matcher(req.modelId()).matches()) {
            throw AdminException.badRequest("malformed model_id '" + req.modelId()
                    + "' — letters/digits then [A-Za-z0-9._:/-], max 200 chars");
        }
        RegistryProvider provider = req.providerName() == null ? null
                : providers.findByName(req.providerName()).orElse(null);
        if (provider == null) {
            throw AdminException.badRequest("unknown provider_name '" + req.providerName()
                    + "' — must name an existing providers row (register the provider first)");
        }
        if (req.routingPatterns() != null) {
            for (String pattern : req.routingPatterns()) {
                try {
                    Pattern.compile(pattern);
                } catch (PatternSyntaxException bad) {
                    throw AdminException.badRequest("routing_pattern '" + pattern
                            + "' does not compile: " + bad.getDescription());
                }
            }
        }
        if (req.enabled() && budgetEnforcementOn
                && (req.inputPer1k() == null || req.outputPer1k() == null)) {
            throw AdminException.badRequest("enabled=true with null pricing while budget enforcement "
                    + "is on — a null-priced model silently bypasses budgets. Set explicit rates "
                    + "(0 for a deliberately free model).");
        }
        List<RegistryModel> others = models.findAll().stream()
                .filter(m -> selfId == null || !Objects.equals(m.getId(), selfId))   // create: no self
                .toList();
        if (req.fallbackModel() != null) {
            if (req.fallbackModel().equals(req.modelId())) {
                throw AdminException.badRequest("fallback_model must not reference the model itself");
            }
            boolean resolves = others.stream().anyMatch(
                    m -> m.isEnabled() && m.getModelId().equals(req.fallbackModel()));
            if (!resolves) {
                throw AdminException.badRequest("fallback_model '" + req.fallbackModel()
                        + "' resolves to nothing — it must name an existing ENABLED registry model");
            }
        }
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

    private static RegistryModel apply(RegistryModel row, RegistryModelRequest req) {
        row.setAliases(req.aliases());
        row.setInputPer1k(req.inputPer1k());
        row.setOutputPer1k(req.outputPer1k());
        row.setContextWindow(req.contextWindow());
        row.setMaxOutput(req.maxOutput());
        row.setCapabilities(req.capabilities());
        row.setFallbackModel(req.fallbackModel());
        row.setRoutingPatterns(req.routingPatterns());
        row.setEnabled(req.enabled());
        row.setDeprecatedAt(req.deprecatedAt());
        row.setTags(req.tags());
        return row;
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
