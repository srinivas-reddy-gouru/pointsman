package io.illg.gateway.guardrail.settings;

import io.illg.gateway.guardrail.GuardrailMode;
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
     * V27's second key: THE SAME ROWS, keyed by scope instead of organisation. NOTHING READS IT -
     * every lookup still goes through {@link #forRule(String, String)} and the organisation map.
     *
     * <p>It exists so the step that changes the resolver to walk a path is a MECHANICAL edit with
     * the lookup already in place, rather than a wide signature change carrying a design decision
     * inside it.
     *
     * <p>No index and no migration: nothing queries the table filtered by scope. The snapshot
     * already loads every row in one pass, so a second key costs a map and one more put.
     *
     * <p>A row whose {@code scope_id} is null appears in the organisation map and NOT here. That
     * asymmetry is deliberate - the column is nullable precisely so an untaught writer leaves a
     * COUNTABLE gap, and a scope map that silently invented a key for those rows would erase the
     * thing being measured.
     */
    private final AtomicReference<Map<UUID, Map<String, Override>>> byScope = new AtomicReference<>(Map.of());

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
        Map<UUID, Map<String, Override>> fresh = new LinkedHashMap<>();
        Map<UUID, Map<String, Override>> freshByScope = new LinkedHashMap<>();
        for (GuardrailTenantSetting row : repo.findAll()) {
            Override override = new Override(row.isEnabled(),
                    GuardrailMode.parse(row.getMode()), row.getParams());
            fresh.computeIfAbsent(row.getOrgId(), k -> new LinkedHashMap<>())
                 .put(row.getRuleKey(), override);
            // same row, same pass, second key - null scope is SKIPPED so the gap stays countable
            if (row.getScopeId() != null) {
                freshByScope.computeIfAbsent(row.getScopeId(), k -> new LinkedHashMap<>())
                        .put(row.getRuleKey(), override);
            }
        }
        snapshot.set(deepImmutable(fresh));
        byScope.set(deepImmutable(freshByScope));
    }

    private static Map<UUID, Map<String, Override>> deepImmutable(Map<UUID, Map<String, Override>> in) {
        Map<UUID, Map<String, Override>> immutable = new LinkedHashMap<>();
        in.forEach((key, rules) -> immutable.put(key, Map.copyOf(rules)));
        return Map.copyOf(immutable);
    }

    /**
     * The override of {@code rule} at {@code scopeId}, or null. NOTHING CALLS THIS YET - it is the
     * lookup the resolver will use once it walks a path, placed here so that change is mechanical.
     */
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
