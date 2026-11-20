package dev.pointsman.gateway.guardrail.settings;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;

/**
 * P5b — one row of DB-truth for a guardrail rule's CHEAP facets (V15). Present = this row's
 * values override the rule's boot {@code *Properties} default; absent = the boot default stands
 * (a fresh install has an empty table and behaves exactly as today). {@code params} is the
 * per-rule JSONB: {@code {max:int}} / {@code {action, types:[...]}} / {@code {types:[...]}} /
 * {@code {models:[...]}} — never regex patterns (those stay boot-config).
 */
@Entity
@Table(name = "guardrail_settings")
public class GuardrailSetting {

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

    /** P5c: the operator's per-rule lever over tenant autonomy (locked | tighten_only | tenant_may_relax). */
    @Column(name = "tenant_policy", nullable = false)
    private String tenantPolicy = "tighten_only";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected GuardrailSetting() { }   // JPA

    public GuardrailSetting(String ruleKey, boolean enabled, String mode, Map<String, Object> params) {
        this.ruleKey = ruleKey;
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
        this.updatedAt = Instant.now();
    }

    public String getRuleKey()          { return ruleKey; }
    public boolean isEnabled()          { return enabled; }
    public String getMode()             { return mode; }
    public String getTenantPolicy()     { return tenantPolicy; }
    public void setTenantPolicy(String p) { this.tenantPolicy = p == null ? "tighten_only" : p; }
    public Map<String, Object> getParams() { return params; }
    public Instant getUpdatedAt()       { return updatedAt; }

    public void apply(boolean enabled, String mode, Map<String, Object> params) {
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
        this.updatedAt = Instant.now();
    }
}
