package dev.pointsman.gateway.registry.admin;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One additional OUTBOUND provider key, beyond the primary that lives on
 * {@link RegistryProvider#getCredentialRef()} (Arc G phase 1, table {@code provider_credentials}).
 *
 * <p><b>Outbound, not inbound.</b> "Credential" already means the inbound virtual key elsewhere in
 * this schema ({@code credential_scope}, {@code count_by credential}). This type is the other
 * thing, and every name on it says {@code providerCredential} so the two vocabularies cannot be
 * confused at a call site.
 *
 * <p><b>A reference, never a secret</b> - {@code credentialRef} is {@code env:NAME}, resolved at
 * ChatModel-build time through the same chain the primary uses, and validated by the same regex.
 * Nothing here ever holds a key.
 *
 * <p><b>Siblings only.</b> The primary stays on the providers row because that is where the admin
 * door and the config-import round-trip write today; {@code ModelRegistry} composes the two into
 * one symmetric pool at load, so a provider with no rows here yields exactly the pool it has
 * always had.
 */
@Entity
@Table(name = "provider_credentials")
public class RegistryProviderCredential {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "provider_id", nullable = false)
    private UUID providerId;

    /** Operator-facing, unique within the provider. Renameable - which is why {@link #getId()},
     *  not this, is what the ledger and metrics correlate on. */
    @Column(name = "label", nullable = false)
    private String label;

    /** {@code env:NAME}. Never resolved into storage. */
    @Column(name = "credential_ref", nullable = false)
    private String credentialRef;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    /**
     * This key's own outbound tokens-per-minute ceiling, or null for none declared - which is
     * infinite headroom, not zero. A NUMBER and deliberately not a vocabulary: no window, no
     * condition, no per-model breakdown. The moment a limit wants one of those it is a RULE, and
     * rules belong to the rules engine, which already has a vocabulary and an audit trail.
     */
    @Column(name = "tpm_limit")
    private Long tpmLimit;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected RegistryProviderCredential() { }

    public RegistryProviderCredential(UUID providerId, String label, String credentialRef,
                                      boolean enabled) {
        this(providerId, label, credentialRef, enabled, null);
    }

    public RegistryProviderCredential(UUID providerId, String label, String credentialRef,
                                      boolean enabled, Long tpmLimit) {
        this.providerId = providerId;
        this.label = label;
        this.credentialRef = credentialRef;
        this.enabled = enabled;
        this.tpmLimit = tpmLimit;
    }

    public UUID getId()               { return id; }
    public UUID getProviderId()       { return providerId; }
    public String getLabel()          { return label; }
    public String getCredentialRef()  { return credentialRef; }
    public boolean isEnabled()        { return enabled; }
    public Long getTpmLimit()         { return tpmLimit; }
    public Instant getCreatedAt()     { return createdAt; }
    public Instant getUpdatedAt()     { return updatedAt; }

    public void setLabel(String label)                     { this.label = label; }
    public void setCredentialRef(String credentialRef)     { this.credentialRef = credentialRef; }
    public void setEnabled(boolean enabled)                { this.enabled = enabled; }
    public void setTpmLimit(Long tpmLimit)                 { this.tpmLimit = tpmLimit; }

    public void touch() { this.updatedAt = Instant.now(); }
}
