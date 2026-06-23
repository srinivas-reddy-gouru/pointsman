package io.illg.gateway.tenancy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A <b>tenant</b> is the unit of isolation in the gateway: the owner of virtual keys, the scope
 * for the semantic cache namespace, and the dimension every usage event and budget rolls up to.
 *
 * <p>One real-world customer (a company, a team, an internal service) maps to one tenant. The
 * tenant's {@link #getId() id} becomes:
 * <ul>
 *   <li>the cache key prefix — {@code <tenantId>:sem:text:…} — so a hit for tenant A can never be
 *       served to tenant B (build-plan invariant&nbsp;#2);</li>
 *   <li>the MDC {@code tenantId} stamped on every log line for that request;</li>
 *   <li>the {@code tenant_id} column on {@link VirtualKey} and {@link UsageEvent}.</li>
 * </ul>
 *
 * <p>Budgets and rate limits deliberately live on the {@link VirtualKey}, not here: the Week&nbsp;4
 * decision was <em>rich per-key scopes</em>, so each key carries its own allow-list and budget and
 * a tenant can hold several keys with different limits.
 */
@Entity
@Table(name = "tenants")
public class Tenant {

    /**
     * Surrogate primary key. A UUID (not an auto-increment integer) so tenant identifiers are not
     * guessable/enumerable and can be minted client-side without a round-trip. The string form is
     * used verbatim as the cache namespace prefix.
     */
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    /** Human-readable display name, e.g. {@code "Acme Corp"}. Not unique — only {@link #id} is. */
    @Column(nullable = false)
    private String name;

    /**
     * Optional tenant-wide monthly spend cap (USD) across <em>all</em> of the tenant's keys;
     * {@code null} = unlimited. Sits above per-key budgets — whichever cap is reached first stops the
     * request. Enforced in Week 4 step 6.
     */
    @Column(name = "monthly_budget_usd")
    private BigDecimal monthlyBudgetUsd;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected Tenant() {
    }

    public Tenant(String name) {
        this.name = name;
        this.createdAt = Instant.now();
    }

    public Tenant(String name, BigDecimal monthlyBudgetUsd) {
        this.name = name;
        this.monthlyBudgetUsd = monthlyBudgetUsd;
        this.createdAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public BigDecimal getMonthlyBudgetUsd() {
        return monthlyBudgetUsd;
    }

    public void setMonthlyBudgetUsd(BigDecimal monthlyBudgetUsd) {
        this.monthlyBudgetUsd = monthlyBudgetUsd;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
