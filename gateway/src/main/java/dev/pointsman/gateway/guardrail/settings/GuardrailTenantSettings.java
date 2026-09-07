package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.GuardrailMode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P5c — the data-plane window onto per-ORG guardrail overrides: an {@link AtomicReference} to an
 * immutable {@code org → (rule → override)} snapshot (the {@link GuardrailSettings} pattern, one
 * level deeper). {@link #forRule} is a pure memory read on the hot path; {@link #reload()} swaps
 * atomically after a committed tenant write.
 *
 * <p>This holder is ONLY the tenant rows — it never clamps. The {@code GuardrailResolver} reads
 * this plus the global snapshot and applies the restrict-only clamp; keeping the clamp out of here
 * means a tenant row is inert data until the resolver gates it (so a bad row can't leak looseness).
 */
@Component
public class GuardrailTenantSettings {

    private static final Logger log = LoggerFactory.getLogger(GuardrailTenantSettings.class);

    /** One org's override of one rule (raw — the resolver decides if/how it applies). */
    public record Override(boolean enabled, GuardrailMode mode, Map<String, Object> params) { }

    private final AtomicReference<Map<UUID, Map<String, Override>>> snapshot = new AtomicReference<>(Map.of());

    /**
     * The scope-keyed map (V27, identity since V28): EVERY row, keyed by the scope it applies at.
     * The resolver's path walk reads it via {@link #forScope}; string lookups still go through
     * {@link #forRule(String, String)} and the organisation map.
     *
     * <p>Since V28 the two maps differ by CONTENT, not by key alone: this one holds tenant AND
     * group rows; the organisation map holds ONLY tenant rows, because {@code forRule} answers
     * "the org's own override" and a workspace's group row silently shadowing it there would
     * apply one team's tightening to the whole organisation.
     */
    private final AtomicReference<Map<UUID, Map<String, Override>>> byScope = new AtomicReference<>(Map.of());
    private final Object reloadLock = new Object();

    private final GuardrailTenantSettingRepository repo;

    public GuardrailTenantSettings(GuardrailTenantSettingRepository repo) {
        this.repo = repo;
    }

    @PostConstruct
    void initialLoad() {
        try {
            reload();
        } catch (RuntimeException e) {
            log.warn("guardrail_tenant_settings unreadable on boot — no tenant overrides apply "
                    + "(every org inherits the global rule): {}", e.toString());
        }
    }

    /** One DB read → one atomic swap. Called at boot and after each committed tenant write. */
    @Transactional(readOnly = true)
    public void reload() {
        synchronized (reloadLock) {   // serialized: a stale read never overtakes a fresh one (slice B)
            Map<UUID, Map<String, Override>> fresh = new LinkedHashMap<>();
            Map<UUID, Map<String, Override>> freshByScope = new LinkedHashMap<>();
            for (GuardrailTenantSetting row : repo.findAll()) {
                Override override = new Override(row.isEnabled(),
                        GuardrailMode.parse(row.getMode()), row.getParams());
                // the org map answers "the org's OWN override" - a group row must never shadow it
                if (row.isTenantRow()) {
                    fresh.computeIfAbsent(row.getOrgId(), k -> new LinkedHashMap<>())
                         .put(row.getRuleKey(), override);
                }
                freshByScope.computeIfAbsent(row.getScopeId(), k -> new LinkedHashMap<>())
                        .put(row.getRuleKey(), override);
            }
            snapshot.set(deepImmutable(fresh));
            byScope.set(deepImmutable(freshByScope));
        }
    }

    private static Map<UUID, Map<String, Override>> deepImmutable(Map<UUID, Map<String, Override>> in) {
        Map<UUID, Map<String, Override>> immutable = new LinkedHashMap<>();
        in.forEach((key, rules) -> immutable.put(key, Map.copyOf(rules)));
        return Map.copyOf(immutable);
    }

    /** Every rule {@code scopeId} holds a row for (empty when it holds none) — the read surface's
     *  honest echo of what a workspace actually wrote, nothing inferred. */
    public Map<String, Override> allForScope(UUID scopeId) {
        Map<String, Override> rules = byScope.get().get(scopeId);
        return rules == null ? Map.of() : rules;
    }

    /** The override of {@code rule} at {@code scopeId}, or null — the lookup each level of the
     *  resolver's path walk goes through. */
    public Override forScope(UUID scopeId, String rule) {
        if (scopeId == null) {
            return null;
        }
        Map<String, Override> rules = byScope.get().get(scopeId);
        return rules == null ? null : rules.get(rule);
    }

    /** The org's override of {@code rule}, or {@code null} if this org has none (→ inherit global).
     *  {@code tenantId} is the org UUID string from the eval loop; a non-UUID scope has no overrides. */
    public Override forRule(String tenantId, String rule) {
        UUID org = parseOrg(tenantId);
        if (org == null) {
            return null;
        }
        Map<String, Override> rules = snapshot.get().get(org);
        return rules == null ? null : rules.get(rule);
    }

    private static UUID parseOrg(String tenantId) {
        if (tenantId == null) {
            return null;
        }
        try {
            return UUID.fromString(tenantId);
        } catch (IllegalArgumentException notAnOrg) {
            return null;   // anon / key-scoped / salted scope — no tenant overrides
        }
    }
}
