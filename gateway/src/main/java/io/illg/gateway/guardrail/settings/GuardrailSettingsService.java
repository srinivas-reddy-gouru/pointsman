package io.illg.gateway.guardrail.settings;

import io.illg.gateway.guardrail.Guardrail;
import io.illg.gateway.guardrail.detect.PiiPatterns;
import io.illg.gateway.tenancy.AdminAuditor;
import io.illg.gateway.tenancy.AdminException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * P5b — the write path for guardrail DB-truth. Validates against the SAME closed vocabularies the
 * rules parse at construction (the ModelValidationContext reuse pattern): {@code rule_key} against
 * the LIVE injected {@link Guardrail} bean names; {@code mode} strictly {@code enforce|monitor};
 * PII {@code types} through {@link PiiPatterns#parseType}; numeric caps as positive ints.
 *
 * <p>All-or-nothing, the registry tail: one transaction writes one row, one audit event
 * ({@code guardrail.settings.update}), and only AFTER COMMIT swaps the snapshot — a rolled-back
 * write bumps nothing, audits nothing, swaps nothing (M-ATOMIC-PUBLISH). Regex patterns are NOT
 * writable here (v1): the two {@code *-blocked-pattern} rules keep their patterns in gateway config.
 */
@Service
public class GuardrailSettingsService {

    private static final Set<String> REGEX_PATTERN_RULES = Set.of("blocked-pattern", "response-blocked-pattern");

    private final GuardrailSettingRepository repo;
    private final GuardrailSettings snapshot;
    private final AdminAuditor auditor;
    private final Set<String> ruleNames;   // the live chain's rule vocabulary

    public GuardrailSettingsService(GuardrailSettingRepository repo, GuardrailSettings snapshot,
                                    AdminAuditor auditor, List<Guardrail> guardrails) {
        this.repo = repo;
        this.snapshot = snapshot;
        this.auditor = auditor;
        this.ruleNames = guardrails.stream().map(Guardrail::name).collect(Collectors.toUnmodifiableSet());
    }

    private static final Set<String> TENANT_POLICIES = Set.of("locked", "tighten_only", "tenant_may_relax");

    /** {@code tenantPolicy} is the OPERATOR's per-rule lever (ADMIN only) — null keeps the row's
     *  current value (or the tighten_only default on create). */
    public record SettingWrite(boolean enabled, String mode, Map<String, Object> params, String tenantPolicy) { }

    /** Validate against the closed vocabularies — reused by the tenant write path (P5c). */
    static String validateFacets(Set<String> ruleNames, String ruleKey, String rawMode,
                                 Map<String, Object> params) {
        if (!ruleNames.contains(ruleKey)) {
            throw AdminException.badRequest("unknown guardrail '" + ruleKey + "' — one of " + ruleNames);
        }
        String mode = rawMode == null ? "" : rawMode.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("enforce") && !mode.equals("monitor")) {
            throw AdminException.badRequest("mode must be 'enforce' or 'monitor', got '" + rawMode + "'");
        }
        Map<String, Object> p = params == null ? Map.of() : params;
        if (REGEX_PATTERN_RULES.contains(ruleKey) && p.containsKey("patterns")) {
            throw AdminException.badRequest("'" + ruleKey + "' patterns are set in gateway config — "
                    + "not editable here (enabled/mode are)");
        }
        if (p.get("max") instanceof Number n) {
            if (n.intValue() < 0) {
                throw AdminException.badRequest("'max' must be a non-negative integer");
            }
        } else if (p.containsKey("max")) {
            throw AdminException.badRequest("'max' must be an integer");
        }
        if (p.get("action") instanceof String a
                && !a.equalsIgnoreCase("block") && !a.equalsIgnoreCase("redact")) {
            throw AdminException.badRequest("'action' must be 'block' or 'redact', got '" + a + "'");
        }
        if (p.get("types") instanceof List<?> types) {
            for (Object t : types) {
                if (PiiPatterns.parseType(String.valueOf(t)).isEmpty()) {
                    throw AdminException.badRequest("unknown PII type '" + t + "' — one of "
                            + java.util.Arrays.toString(PiiPatterns.Type.values()));
                }
            }
        }
        return mode;
    }

    @Transactional
    public void update(String ruleKey, SettingWrite write) {
        String mode = validateFacets(ruleNames, ruleKey, write.mode(), write.params());
        Map<String, Object> params = write.params() == null ? Map.of() : write.params();
        String policy = write.tenantPolicy();
        if (policy != null && !TENANT_POLICIES.contains(policy)) {
            throw AdminException.badRequest("tenant_policy must be one of " + TENANT_POLICIES
                    + ", got '" + policy + "'");
        }

        // ── one row, one audit, snapshot swap ONLY after commit ──
        GuardrailSetting row = repo.findById(ruleKey)
                .map(existing -> { existing.apply(write.enabled(), mode, params); return existing; })
                .orElseGet(() -> new GuardrailSetting(ruleKey, write.enabled(), mode, params));
        if (policy != null) {
            row.setTenantPolicy(policy);
        }
        repo.save(row);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rule", ruleKey);
        detail.put("enabled", write.enabled());
        detail.put("mode", mode);
        if (policy != null) {
            detail.put("tenant_policy", policy);
        }
        auditor.record("guardrail.settings.update", "guardrail_settings", null, detail);
        reloadAfterCommit();
    }

    /** The live rule vocabulary (the tenant service validates against the same set). */
    Set<String> ruleNames() {
        return ruleNames;
    }

    /** The registry tail: the snapshot swaps only after the write COMMITS (rollback swaps nothing). */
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
