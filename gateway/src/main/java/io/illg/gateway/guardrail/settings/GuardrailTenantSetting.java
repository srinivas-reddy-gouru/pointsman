package io.illg.gateway.guardrail.settings;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serializable;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * P5c — one org's RESTRICT-ONLY override of a guardrail rule (V17). A row can only make a rule
 * STRICTER than the global floor; that invariant is enforced at RESOLVE time by the clamp
 * ({@code GuardrailResolver}), so even a validated-but-loosening row cannot loosen the effective
 * rule. Present = this org tightens; absent = the org inherits the global rule unchanged.
 */
@Entity
@Table(name = "guardrail_tenant_settings")
@IdClass(GuardrailTenantSetting.Key.class)
public class GuardrailTenantSetting {

    @Id
    @Column(name = "org_id", nullable = false, updatable = false)
    private UUID orgId;

    @Id
    @Column(name = "rule_key", nullable = false, updatable = false)
    private String ruleKey;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "mode", nullable = false)
    private String mode;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "params", nullable = false)
    private Map<String, Object> params = Map.of();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected GuardrailTenantSetting() { }

    public GuardrailTenantSetting(UUID orgId, String ruleKey, boolean enabled, String mode, Map<String, Object> params) {
        this.orgId = orgId;
        this.ruleKey = ruleKey;
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
    }

    public UUID getOrgId()              { return orgId; }
    public String getRuleKey()          { return ruleKey; }
    public boolean isEnabled()          { return enabled; }
    public String getMode()             { return mode; }
    public Map<String, Object> getParams() { return params; }

    public void apply(boolean enabled, String mode, Map<String, Object> params) {
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
        this.updatedAt = Instant.now();
    }

    /** Composite PK. */
    public static class Key implements Serializable {
        private UUID orgId;
        private String ruleKey;
        public Key() { }
        public Key(UUID orgId, String ruleKey) { this.orgId = orgId; this.ruleKey = ruleKey; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Key k)) return false;
            return Objects.equals(orgId, k.orgId) && Objects.equals(ruleKey, k.ruleKey);
        }
        @Override public int hashCode() { return Objects.hash(orgId, ruleKey); }
    }
}
