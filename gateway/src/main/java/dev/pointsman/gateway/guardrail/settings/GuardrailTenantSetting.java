package dev.pointsman.gateway.guardrail.settings;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import dev.pointsman.gateway.core.store.Derivation;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serializable;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One scope's RESTRICT-ONLY override of a guardrail rule (V17, re-keyed by V28). A row can only
 * make a rule STRICTER than what resolves above it; that invariant is enforced at RESOLVE time by
 * the clamp ({@code GuardrailResolver}), so even a validated-but-loosening row cannot loosen the
 * effective rule. Present = this scope tightens; absent = the scope inherits unchanged.
 *
 * <h2>Identity is the scope (V28)</h2>
 * The row's key is {@code (scope_id, rule_key)}: a TENANT row lives at
 * {@link Derivation#orgScopeId}, a workspace's GROUP row at {@link Derivation#appScopeId}, so one
 * organisation holds its own row and each of its workspaces' rows for the same rule side by side.
 * The scope is set AT CONSTRUCTION - the V27 "countable gap" (a nullable column an untaught
 * writer could leave empty) is over; V28 makes a scopeless row unrepresentable.
 *
 * <p>{@code org_id} stays as DATA rather than identity: it is the tenant boundary authorization
 * and the audit trail speak in, and for a GROUP row it names the organisation the workspace
 * belongs to.
 */
@Entity
@Table(name = "guardrail_tenant_settings")
@IdClass(GuardrailTenantSetting.Key.class)
public class GuardrailTenantSetting {

    @Id
    @Column(name = "scope_id", nullable = false, updatable = false)
    private UUID scopeId;

    @Id
    @Column(name = "rule_key", nullable = false, updatable = false)
    private String ruleKey;

    @Column(name = "org_id", nullable = false, updatable = false)
    private UUID orgId;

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

    /** A TENANT row: the organisation's own override, at the org's scope. */
    public GuardrailTenantSetting(UUID orgId, String ruleKey, boolean enabled, String mode, Map<String, Object> params) {
        init(Derivation.orgScopeId(orgId), orgId, ruleKey, enabled, mode, params);
    }

    /** A GROUP row: one workspace's override, at the app's scope, inside {@code orgId}'s boundary. */
    public GuardrailTenantSetting(UUID orgId, UUID appId, String ruleKey, boolean enabled, String mode, Map<String, Object> params) {
        init(Derivation.appScopeId(appId), orgId, ruleKey, enabled, mode, params);
    }

    private void init(UUID scopeId, UUID orgId, String ruleKey, boolean enabled, String mode, Map<String, Object> params) {
        this.scopeId = scopeId;
        this.orgId = orgId;
        this.ruleKey = ruleKey;
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
    }

    public UUID getScopeId()            { return scopeId; }
    public UUID getOrgId()              { return orgId; }
    public String getRuleKey()          { return ruleKey; }
    public boolean isEnabled()          { return enabled; }
    public String getMode()             { return mode; }
    public Map<String, Object> getParams() { return params; }

    /** Is this the organisation's own (TENANT) row, as opposed to one of its workspaces' rows? */
    public boolean isTenantRow() {
        return scopeId.equals(Derivation.orgScopeId(orgId));
    }

    public void apply(boolean enabled, String mode, Map<String, Object> params) {
        this.enabled = enabled;
        this.mode = mode;
        this.params = params == null ? Map.of() : params;
        this.updatedAt = Instant.now();
    }

    /** Composite PK: the scope and the rule (V28). */
    public static class Key implements Serializable {
        private UUID scopeId;
        private String ruleKey;
        public Key() { }
        public Key(UUID scopeId, String ruleKey) { this.scopeId = scopeId; this.ruleKey = ruleKey; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Key k)) return false;
            return Objects.equals(scopeId, k.scopeId) && Objects.equals(ruleKey, k.ruleKey);
        }
        @Override public int hashCode() { return Objects.hash(scopeId, ruleKey); }
    }
}
