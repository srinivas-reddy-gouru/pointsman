package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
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
    private final java.util.Map<String, java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor>> descriptorsByRule;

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
        write(orgId, null, ruleKey, write);
    }

    /**
     * The GROUP write: one workspace's RESTRICT-ONLY row, at the app's scope, inside {@code orgId}'s
     * boundary. Same validation, same unruled-param refusal, same secret-merge, same audited
     * all-or-nothing tail as the tenant write - ONE write path, two row shapes. The caller
     * (ControlController) has already authorized against the workspace via {@code WorkspaceScope}
     * (visible + manage); like the tenant write, this path is not the security boundary - the
     * resolve-time clamp is, and a group row can only TIGHTEN whatever resolves above it
     * ({@code GuardrailResolver.mayRelax} is TENANT-only, so even a relax policy never lets a
     * group loosen).
     */
    @Transactional
    public void updateGroup(UUID orgId, UUID appId, String ruleKey, TenantWrite write) {
        write(orgId, appId, ruleKey, write);
    }

    /** {@code appId} null = the org's own TENANT row; non-null = that workspace's GROUP row. */
    private void write(UUID orgId, UUID appId, String ruleKey, TenantWrite write) {
        refuseUnruledParams(ruleKey, write.params());
        String mode = GuardrailSettingsService.validateFacets(ruleNames, descriptorsByRule, ruleKey, write.mode(), write.params());
        UUID scopeId = appId == null
                ? dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId)
                : dev.pointsman.gateway.core.store.Derivation.appScopeId(appId);
        GuardrailTenantSetting existing = repo.findById(new GuardrailTenantSetting.Key(scopeId, ruleKey)).orElse(null);
        // the same secret-merge the global path applies (one rule, two write paths, one source)
        Map<String, Object> params = GuardrailSettingsService.canonicalizeTypes(
                GuardrailSettingsService.mergeSecrets(
                        descriptorsByRule.getOrDefault(ruleKey, java.util.List.of()),
                        write.params(), existing == null ? Map.of() : existing.getParams()));

        GuardrailTenantSetting row = existing;
        if (row != null) {
            row.apply(write.enabled(), mode, params);
        } else {
            row = appId == null
                    ? new GuardrailTenantSetting(orgId, ruleKey, write.enabled(), mode, params)
                    : new GuardrailTenantSetting(orgId, appId, ruleKey, write.enabled(), mode, params);
        }
        repo.save(row);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("org", orgId.toString());
        if (appId != null) {
            detail.put("workspace", appId.toString());
        }
        detail.put("rule", ruleKey);
        detail.put("enabled", write.enabled());
        detail.put("mode", mode);
        auditor.record(appId == null ? "guardrail.tenant_settings.update" : "guardrail.workspace_settings.update",
                "guardrail_tenant_settings", orgId, detail);
        reloadAfterCommit();
    }

    /**
     * Lying-control fix: refuse a TENANT write of a param whose composition direction is
     * {@link dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp#UNRULED}.
     *
     * <p>An UNRULED param has no ruled way to combine a tenant value with the global one, so
     * {@link GuardrailResolver} never composes it and the data plane reads the GLOBAL value
     * forever. Before this check the write was validated, stored per organisation and echoed
     * back on the tenant surface - a tenant admin configured a detection set, saw success, saw
     * their value returned, and it changed nothing. Six params across five rules are affected:
     * both PII rules' {@code types}, Azure's {@code categories} and {@code severity-threshold},
     * and the Mistral and OpenAI moderation {@code categories}.
     *
     * <p><b>Why here and not in the shared validator.</b> The tenant path delegates its shape
     * validation to {@link GuardrailSettingsService#validateFacets}, which the GLOBAL path calls
     * too - and every one of these rules genuinely READS its global value. A refusal in the
     * shared validator would break the write that works in order to fix the one that does not.
     * The asymmetry is the point, so the check lives on the asymmetric path, ahead of the
     * delegation.
     *
     * <p>An unknown {@code ruleKey} has no descriptors and falls through to the validator, which
     * owns that message.
     */
    private void refuseUnruledParams(String ruleKey, Map<String, Object> params) {
        if (params == null || params.isEmpty()) {
            return;
        }
        List<String> refused = descriptorsByRule.getOrDefault(ruleKey, List.of()).stream()
                .filter(d -> d.clamp() == dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.UNRULED)
                .map(dev.pointsman.gateway.guardrail.ParamDescriptor::name)
                .filter(params::containsKey)
                .toList();
        if (refused.isEmpty()) {
            return;
        }
        throw AdminException.badRequest("'" + String.join("', '", refused) + "' cannot be set per "
                + "organisation on '" + ruleKey + "': there is no ruled way to combine a tenant "
                + "value with the operator's, so the gateway reads the global value. Accepting "
                + "this write would report a change that never takes effect. Set enabled and mode "
                + "here; ask the operator to change these.");
    }

    /** M-1: the control-plane change seam (see ControlPlaneChange); null in hand-built fixtures. */
    private dev.pointsman.gateway.control.ControlPlaneChange controlChange;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setControlChange(dev.pointsman.gateway.control.ControlPlaneChange controlChange) {
        this.controlChange = controlChange;
    }

    private void reloadAfterCommit() {
        if (controlChange != null) {
            controlChange.changed();   // M-1: every instance reloads, this one first
            return;
        }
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
