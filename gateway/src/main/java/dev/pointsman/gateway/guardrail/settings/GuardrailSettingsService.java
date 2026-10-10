package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.detect.PiiPatterns;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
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
    /** The live rules, for a patch's absent fields: their current effective enabled/mode (row, else boot config). */
    private final Map<String, Guardrail> rulesByName;
    /** UX-4: the same declarations the editor renders from, keyed by rule - one source, two consumers. */
    private final Map<String, java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor>> descriptorsByRule;

    public GuardrailSettingsService(GuardrailSettingRepository repo, GuardrailSettings snapshot,
                                    AdminAuditor auditor, List<Guardrail> guardrails) {
        this.repo = repo;
        this.snapshot = snapshot;
        this.auditor = auditor;
        this.ruleNames = guardrails.stream().map(Guardrail::name).collect(Collectors.toUnmodifiableSet());
        this.rulesByName = guardrails.stream().collect(Collectors.toUnmodifiableMap(Guardrail::name, g -> g, (a, b) -> a));
        this.descriptorsByRule = guardrails.stream().collect(Collectors.toUnmodifiableMap(
                Guardrail::name, Guardrail::paramDescriptors, (a, b) -> a));
    }

    private static final Set<String> TENANT_POLICIES = Set.of("locked", "tighten_only", "tenant_may_relax");

    /** {@code tenantPolicy} is the OPERATOR's per-rule lever (ADMIN only) — null keeps the row's
     *  current value (or the tighten_only default on create). */
    public record SettingWrite(Boolean enabled, String mode, Map<String, Object> params, String tenantPolicy) { }

    /** Validate against the closed vocabularies — reused by the tenant write path (P5c). */
    static String validateFacets(Set<String> ruleNames, String ruleKey, String rawMode,
                                 Map<String, Object> params) {
        return validateFacets(ruleNames, Map.of(), ruleKey, rawMode, params);
    }

    /** UX-4: descriptor-driven — the SAME declarations the editor renders from are what the write
     *  path enforces (shapes, members, ranges, https-only urls, and the class rule: a BOOT param's
     *  write is REFUSED, the {@code patterns} precedent generalized — the store accepting a value
     *  nothing reads would be a lying control with a persistence layer behind it). Params with no
     *  descriptor keep the legacy posture (accepted; the editor renders them read-only). */
    static String validateFacets(Set<String> ruleNames,
                                 Map<String, java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor>> descriptorsByRule,
                                 String ruleKey, String rawMode, Map<String, Object> params) {
        if (!ruleNames.contains(ruleKey)) {
            throw AdminException.badRequest("unknown guardrail '" + ruleKey + "' - one of " + ruleNames);
        }
        String mode = rawMode == null ? "" : rawMode.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("enforce") && !mode.equals("monitor")) {
            throw AdminException.badRequest("mode must be 'enforce' or 'monitor', got '" + rawMode + "'");
        }
        Map<String, Object> p = params == null ? Map.of() : params;
        if (REGEX_PATTERN_RULES.contains(ruleKey) && p.containsKey("patterns")) {
            throw AdminException.badRequest("'" + ruleKey + "' patterns are set in gateway config - "
                    + "not editable here (enabled/mode are)");
        }
        for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptorsByRule.getOrDefault(ruleKey, java.util.List.of())) {
            if (!p.containsKey(d.name())) {
                continue;
            }
            Object v = p.get(d.name());
            if (d.clazz() == dev.pointsman.gateway.guardrail.ParamDescriptor.Clazz.BOOT) {
                throw AdminException.badRequest("'" + d.name() + "' is read when the gateway boots, "
                        + "not on each request - a stored change would never take effect, so it is "
                        + "refused here; set it in gateway config and restart");
            }
            if (d.secret() && v == null) {
                continue;   // the ruled clear sentinel: explicit null unsets a stored secret
            }
            switch (d.shape()) {
                case BOUNDED_INT -> {
                    if (!(v instanceof Number n) || n.doubleValue() != Math.floor(n.doubleValue())) {
                        throw AdminException.badRequest("'" + d.name() + "' must be an integer");
                    }
                    int i = n.intValue();
                    if (i < d.min() || i > d.max()) {
                        throw AdminException.badRequest("'" + d.name() + "' must be between "
                                + d.min() + " and " + d.max() + ", got " + i);
                    }
                }
                // Member matching is case-INSENSITIVE because the read paths are (parseType
                // uppercases, stringSetParam lowercases, casing/target equalsIgnoreCase; the
                // contains operator read was the one exact-case hole, normalized this slice) —
                // the validator must accept exactly what the read path honors, no more, no less.
                case ENUM -> {
                    String s = String.valueOf(v);
                    if (d.members().stream().noneMatch(m -> m.equalsIgnoreCase(s))) {
                        throw AdminException.badRequest("'" + d.name() + "' must be one of "
                                + d.members() + ", got '" + s + "'");
                    }
                }
                case STRING_SET -> {
                    if (!(v instanceof java.util.List<?> list)) {
                        throw AdminException.badRequest("'" + d.name() + "' must be a list");
                    }
                    if (d.members() != null) {
                        for (Object e : list) {
                            String s = String.valueOf(e);
                            boolean ok = d.members().stream().anyMatch(m -> m.equalsIgnoreCase(s));
                            // 'types' carries the detector vocabulary, and parseType honors input
                            // ALIASES (CC, US_SSN, ...) at read - rejecting one here would break
                            // the named rule in the strict direction (and previously-accepted
                            // admin writes with it). Accepted, then canonicalized on store.
                            if (!ok && "types".equals(d.name())) {
                                ok = PiiPatterns.parseType(s).isPresent();
                            }
                            if (!ok) {
                                throw AdminException.badRequest("'" + d.name() + "' entries must be "
                                        + "from " + d.members() + ", got '" + e + "'");
                            }
                        }
                    }
                }
                case BOOL -> {
                    if (!(v instanceof Boolean)) {
                        throw AdminException.badRequest("'" + d.name() + "' must be true or false");
                    }
                }
                case URL -> {
                    if (!(v instanceof String s) || !s.startsWith("https://")) {
                        throw AdminException.badRequest("'" + d.name() + "' must use https");
                    }
                    try {
                        dev.pointsman.gateway.registry.EgressPolicy.checkConfigurationIfActive(s);   // Q10.09
                    } catch (dev.pointsman.gateway.registry.EgressPolicy.DestinationRefused refused) {
                        throw AdminException.badRequest("'" + d.name() + "': " + refused.getMessage());
                    }
                }
                case STRING -> {
                    if (!(v instanceof String)) {
                        throw AdminException.badRequest("'" + d.name() + "' must be a string");
                    }
                }
            }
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
                    throw AdminException.badRequest("unknown PII type '" + t + "' - one of "
                            + java.util.Arrays.toString(PiiPatterns.Type.values()));
                }
            }
        }
        return mode;
    }

    /** UX-4 alias ruling: an accepted {@code types} alias is stored as its CANONICAL enum name
     *  ("cc" -> CREDIT_CARD, "email" -> EMAIL) so clients keep their spellings while stored
     *  configuration stays uniform. Values validation already rejected never reach here changed;
     *  a canonical value round-trips byte-identical. Shared with the tenant write path. */
    static Map<String, Object> canonicalizeTypes(Map<String, Object> params) {
        if (params == null) {
            return Map.of();
        }
        if (!(params.get("types") instanceof List<?> raw)) {
            return params;
        }
        List<String> canonical = raw.stream()
                .map(o -> PiiPatterns.parseType(String.valueOf(o))
                        .map(Enum::name).orElse(String.valueOf(o)))
                .toList();
        Map<String, Object> out = new LinkedHashMap<>(params);
        out.put("types", canonical);
        return out;
    }

    /** UX-4 secret-merge (ruled): a value the server never discloses cannot be deleted by
     *  omission - omission is the only thing a correct client can send, since the projection
     *  never echoes a secret. For each SECRET descriptor: absent from the incoming params
     *  preserves the stored value; an explicit JSON null is the clear sentinel and removes it.
     *  Ordinary params keep wholesale-replace semantics - the client can read those back, so
     *  absence honestly means removal. Driven by the descriptor, never a rule-name case.
     *  Closes a wipe that PRE-DATES the descriptor work (the old hand-kept facet lists sent
     *  empty params on every state toggle). */
    static Map<String, Object> mergeSecrets(java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> descriptors,
                                            Map<String, Object> incoming, Map<String, Object> stored) {
        Map<String, Object> out = new LinkedHashMap<>(incoming == null ? Map.of() : incoming);
        for (dev.pointsman.gateway.guardrail.ParamDescriptor d : descriptors) {
            if (!d.secret()) {
                continue;
            }
            if (!out.containsKey(d.name())) {
                Object kept = stored.get(d.name());
                if (kept != null) {
                    out.put(d.name(), kept);
                }
            } else if (out.get(d.name()) == null) {
                out.remove(d.name());   // the explicit clear sentinel
            }
        }
        return out;
    }

    @Transactional
    public void update(String ruleKey, SettingWrite write) {
        // A PATCH: an absent enabled or mode keeps the rule's current value - the stored row's, else the rule's
        // effective (boot) state. Until v1 qualification gate 6 an absent enabled read as false (a mode-only patch
        // switched the rule off, with a 204) and an absent mode was refused.
        GuardrailSetting existing = repo.findById(ruleKey).orElse(null);
        Guardrail rule = rulesByName.get(ruleKey);   // null: validateFacets refuses the unknown rule below
        String rawMode = write.mode() != null ? write.mode()
                : existing != null ? existing.getMode()
                : rule != null ? rule.mode().name() : null;
        boolean enabled = write.enabled() != null ? write.enabled()
                : existing != null ? existing.isEnabled()
                : rule != null && rule.enabled();
        String mode = validateFacets(ruleNames, descriptorsByRule, ruleKey, rawMode, write.params());
        Map<String, Object> params = canonicalizeTypes(mergeSecrets(
                descriptorsByRule.getOrDefault(ruleKey, java.util.List.of()),
                write.params(), existing == null ? Map.of() : existing.getParams()));
        String policy = write.tenantPolicy();
        if (policy != null && !TENANT_POLICIES.contains(policy)) {
            throw AdminException.badRequest("tenant_policy must be one of " + TENANT_POLICIES
                    + ", got '" + policy + "'");
        }

        // ── one row, one audit, snapshot swap ONLY after commit ──
        GuardrailSetting row = existing != null
                ? applyTo(existing, enabled, mode, params)
                : new GuardrailSetting(ruleKey, enabled, mode, params);
        if (policy != null) {
            row.setTenantPolicy(policy);
        }
        repo.save(row);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rule", ruleKey);
        detail.put("enabled", enabled);   // the value applied (a patch may omit it)
        detail.put("mode", mode);
        if (policy != null) {
            detail.put("tenant_policy", policy);
        }
        auditor.record("guardrail.settings.update", "guardrail_settings", null, detail);
        reloadAfterCommit();
    }

    private static GuardrailSetting applyTo(GuardrailSetting row, boolean enabled, String mode,
                                            Map<String, Object> params) {
        row.apply(enabled, mode, params);
        return row;
    }

    /** The live rule vocabulary (the tenant service validates against the same set). */
    Set<String> ruleNames() {
        return ruleNames;
    }

    /** The registry tail: the snapshot swaps only after the write COMMITS (rollback swaps nothing). */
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
