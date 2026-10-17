package dev.pointsman.gateway.registry.admin;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A row of the {@code providers} table (V7) — the CONTROL-PLANE representation of one provider
 * (design §9). {@code adapterType} decides how requests are served: {@code openai_compatible} →
 * the generic adapter parameterized by this row; {@code openai}/{@code anthropic}/{@code ollama} →
 * the existing code-backed beans. {@code credentialRef} is a REFERENCE ({@code env:NAME}) — the
 * secret itself never touches the database. No JPA associations (the identity-tables discipline):
 * {@code models.provider_id} is a plain UUID column; the FK lives only in V7.
 */
@Entity
@Table(name = "providers")
public class RegistryProvider {

    /** All JPA writers, including legacy PUT, import and probes, participate. */
    @jakarta.persistence.Version
    @Column(name = "edit_version", nullable = false)
    private long editVersion;

    public String getRevision() { return Long.toUnsignedString(editVersion, 36); }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "name", nullable = false, unique = true)
    private String name;

    @Column(name = "adapter_type", nullable = false)
    private String adapterType;

    @Column(name = "base_url")
    private String baseUrl;

    /** e.g. {@code env:DEEPSEEK_API_KEY} — resolved at ChatModel-build time, never stored resolved. */
    @Column(name = "credential_ref")
    private String credentialRef;

    /** The PRIMARY credential's ceiling (Arc G phase 4). It sits here because
     *  {@link #credentialRef} does: phase 1 composed the pool as primary-from-providers plus
     *  siblings-from-provider_credentials rather than backfilling, so the primary's limit follows
     *  its ref or the pool becomes asymmetric in a way an operator cannot see. */
    @Column(name = "credential_tpm_limit")
    private Long credentialTpmLimit;

    /** The CLOSED per-vendor flag set (design §9). Native JSONB. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "quirks", nullable = false)
    private Map<String, Object> quirks = Map.of();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "extra_headers", nullable = false)
    private Map<String, Object> extraHeaders = Map.of();

    @Column(name = "timeout_ms")
    private Integer timeoutMs;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    /** Last health-probe outcome (Phase 2 commit 4); null = never probed. */
    @Column(name = "probe_status")
    private String probeStatus;

    @Column(name = "probe_at")
    private Instant probeAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected RegistryProvider() { }   // JPA

    public RegistryProvider(String name, String adapterType) {
        this.name = name;
        this.adapterType = adapterType;
    }

    public UUID getId()                          { return id; }
    public String getName()                      { return name; }
    public String getAdapterType()               { return adapterType; }
    public String getBaseUrl()                   { return baseUrl; }
    public String getCredentialRef()             { return credentialRef; }
    public Long getCredentialTpmLimit()          { return credentialTpmLimit; }
    public Map<String, Object> getQuirks()       { return quirks; }
    public Map<String, Object> getExtraHeaders() { return extraHeaders; }
    public Integer getTimeoutMs()                { return timeoutMs; }
    public boolean isEnabled()                   { return enabled; }
    public String getProbeStatus()               { return probeStatus; }
    public Instant getProbeAt()                  { return probeAt; }
    public Instant getCreatedAt()                { return createdAt; }
    public Instant getUpdatedAt()                { return updatedAt; }

    public void setName(String name)                       { this.name = name; }
    public void setAdapterType(String adapterType)         { this.adapterType = adapterType; }
    public void setBaseUrl(String baseUrl)                 { this.baseUrl = baseUrl; }
    public void setCredentialRef(String credentialRef)     { this.credentialRef = credentialRef; }
    public void setCredentialTpmLimit(Long limit)          { this.credentialTpmLimit = limit; }
    public void setQuirks(Map<String, Object> quirks) {
        this.quirks = quirks == null ? Map.of() : quirks;
    }
    public void setExtraHeaders(Map<String, Object> extraHeaders) {
        this.extraHeaders = extraHeaders == null ? Map.of() : extraHeaders;
    }
    public void setTimeoutMs(Integer timeoutMs)            { this.timeoutMs = timeoutMs; }
    public void setEnabled(boolean enabled)                { this.enabled = enabled; }
    public void setProbeStatus(String probeStatus)         { this.probeStatus = probeStatus; }
    public void setProbeAt(Instant probeAt)                { this.probeAt = probeAt; }
    public void touch()                                    { this.updatedAt = Instant.now(); }
}
