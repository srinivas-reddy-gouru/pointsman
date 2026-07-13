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
        for (GuardrailTenantSetting row : repo.findAll()) {
            fresh.computeIfAbsent(row.getOrgId(), k -> new LinkedHashMap<>())
                 .put(row.getRuleKey(), new Override(row.isEnabled(),
                         GuardrailMode.parse(row.getMode()), row.getParams()));
        }
        // deep-immutable copy
        Map<UUID, Map<String, Override>> immutable = new LinkedHashMap<>();
        fresh.forEach((org, rules) -> immutable.put(org, Map.copyOf(rules)));
        snapshot.set(Map.copyOf(immutable));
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
