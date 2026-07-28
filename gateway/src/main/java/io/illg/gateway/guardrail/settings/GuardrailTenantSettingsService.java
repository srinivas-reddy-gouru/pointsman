package io.illg.gateway.guardrail.settings;

import io.illg.gateway.guardrail.Guardrail;
import io.illg.gateway.tenancy.AdminAuditor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * P5c — the tenant write path. A TENANT_ADMIN (or ADMIN) writes an org's RESTRICT-ONLY override.
 * Validation reuses the same closed vocabularies as the global path
 * ({@link GuardrailSettingsService#validateFacets}); the body carries NO {@code tenant_policy}
 * (that operator lever is ADMIN-only, structurally absent here). A validated-but-loosening row is
 * still harmless: the {@link GuardrailResolver} clamp neutralizes it at resolve time, so this
 * write path is not the security boundary — the clamp is.
 *
 * <p>All-or-nothing tail (the registry pattern): one row, one audit, the per-org snapshot swaps
 * ONLY after commit.
 */
@Service
public class GuardrailTenantSettingsService {

    private final GuardrailTenantSettingRepository repo;
    private final GuardrailTenantSettings snapshot;
    private final AdminAuditor auditor;
    private final Set<String> ruleNames;
    private final java.util.Map<String, java.util.List<io.illg.gateway.guardrail.ParamDescriptor>> descriptorsByRule;

    public GuardrailTenantSettingsService(GuardrailTenantSettingRepository repo,
                                          GuardrailTenantSettings snapshot,
                                          AdminAuditor auditor, List<Guardrail> guardrails) {
        this.repo = repo;
        this.snapshot = snapshot;
        this.auditor = auditor;
        this.ruleNames = guardrails.stream().map(Guardrail::name).collect(Collectors.toUnmodifiableSet());
        this.descriptorsByRule = guardrails.stream().collect(Collectors.toUnmodifiableMap(
                Guardrail::name, Guardrail::paramDescriptors, (a, b) -> a));
    }

    public record TenantWrite(boolean enabled, String mode, Map<String, Object> params) { }

    @Transactional
    public void update(UUID orgId, String ruleKey, TenantWrite write) {
        String mode = GuardrailSettingsService.validateFacets(ruleNames, descriptorsByRule, ruleKey, write.mode(), write.params());
        GuardrailTenantSetting existing = repo.findById(new GuardrailTenantSetting.Key(orgId, ruleKey)).orElse(null);
        // the same secret-merge the global path applies (one rule, two write paths, one source)
        Map<String, Object> params = GuardrailSettingsService.canonicalizeTypes(
                GuardrailSettingsService.mergeSecrets(
                        descriptorsByRule.getOrDefault(ruleKey, java.util.List.of()),
                        write.params(), existing == null ? Map.of() : existing.getParams()));

        GuardrailTenantSetting row = existing;
        if (row != null) {
            row.apply(write.enabled(), mode, params);
        } else {
            row = new GuardrailTenantSetting(orgId, ruleKey, write.enabled(), mode, params);
        }
        repo.save(row);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("org", orgId.toString());
        detail.put("rule", ruleKey);
        detail.put("enabled", write.enabled());
        detail.put("mode", mode);
        auditor.record("guardrail.tenant_settings.update", "guardrail_tenant_settings", orgId, detail);
        reloadAfterCommit();
    }

    private void reloadAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    snapshot.reload();
                }
            });
        } else {
            snapshot.reload();
        }
    }
}
