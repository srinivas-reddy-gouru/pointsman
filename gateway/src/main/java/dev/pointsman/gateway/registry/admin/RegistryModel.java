package dev.pointsman.gateway.registry.admin;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A row of the {@code models} table — the CONTROL-PLANE representation of one model (V6). Mutated
 * only by the registry admin path; the request hot path never touches this class or its repository
 * (the plane-separation invariant) — it reads the immutable {@code RegistrySnapshot} built from
 * these rows by {@code ModelRegistry.reload()}.
 *
 * <p>Phase 1: {@link #providerName} references an existing <em>code</em> provider by {@code name()}
 * ("openai" / "anthropic" / "ollama"), validated on write. The {@code providers} table is Phase 2.
 *
 * <p>Column types mirror V6 exactly so {@code ddl-auto: validate} keeps booting: JSONB capabilities,
 * {@code TEXT[]} aliases/tags, {@code NUMERIC(12,6)} prices, TIMESTAMPTZ instants.
 */
@Entity
@Table(name = "models", uniqueConstraints = @UniqueConstraint(columnNames = {"provider_id", "model_id"}))
public class RegistryModel {

    /** All JPA writers, including legacy PUT, import and probes, participate. */
    @jakarta.persistence.Version
    @Column(name = "edit_version", nullable = false)
    private long editVersion;

    public String getRevision() { return Long.toUnsignedString(editVersion, 36); }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    /**
     * FK to {@code providers.id} (V7; {@code ON DELETE RESTRICT} lives in the migration). A plain
     * UUID column, no JPA association — the identity-tables discipline. Phase 1's
     * {@code provider_name} string was migrated to this FK by V7 with bindings preserved
     * (ProvidersMigrationBindingTest).
     */
    @Column(name = "provider_id", nullable = false)
    private UUID providerId;

    @Column(name = "model_id", nullable = false)
    private String modelId;

    /** Alias ids that resolve to this model. Native {@code text[]} on Postgres. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "aliases")
    private List<String> aliases;

    /** V68 (PF-AO-1): extra exact native response ids accepted as this row's serving identity; model_id always is. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "accepted_response_models", nullable = false)
    private List<String> acceptedResponseModels = new java.util.ArrayList<>();

    @Column(name = "input_per_1k", precision = 12, scale = 6)
    private BigDecimal inputPer1k;

    /** Per-1k rate for cache-served prompt tokens. NULL = undeclared, priced at {@code inputPer1k}. */
    @Column(name = "cache_read_per_1k")
    private BigDecimal cacheReadPer1k;

    /** Per-1k rate for cache-written prompt tokens. NULL = undeclared, priced at {@code inputPer1k}. */
    @Column(name = "cache_write_per_1k")
    private BigDecimal cacheWritePer1k;

    @Column(name = "output_per_1k", precision = 12, scale = 6)
    private BigDecimal outputPer1k;

    @Column(name = "context_window")
    private Integer contextWindow;

    @Column(name = "max_output")
    private Integer maxOutput;

    /** A separate input ceiling below the shared window, where a provider publishes one (V49).
     *  Null means none is known - never derived from the window minus the output cap. */
    @Column(name = "max_input")
    private Integer maxInput;

    /** What the PROVIDER does when input plus requested output exceeds the window (V49):
     *  {@code REFUSE} (the reading assumed when null) or {@code TRUNCATE}. */
    @Column(name = "context_overflow")
    private String contextOverflow;

    /** e.g. {@code {"vision": true, "tools": false}}. Native JSONB on Postgres. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "capabilities", nullable = false)
    private Map<String, Object> capabilities = Map.of();

    @Column(name = "fallback_model")
    private String fallbackModel;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = false;

    @Column(name = "deprecated_at")
    private Instant deprecatedAt;

    /** Provider-mirror lifecycle (V11) — monotonic, orthogonal to {@link #enabled} (REQ-REG-03). */
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "lifecycle", nullable = false)
    private dev.pointsman.gateway.registry.Lifecycle lifecycle = dev.pointsman.gateway.registry.Lifecycle.ACTIVE;

    /** Required when DEPRECATED (REQ-REG-04) — drives the countdown alerts. */
    @Column(name = "retirement_date")
    private Instant retirementDate;

    /** The LIFECYCLE edge: one hop, admin-authored, must reference an existing non-RETIRED model
     *  (REQ-REG-01/04). Distinct from {@link #fallbackModel} (availability) — never conflated. */
    @Column(name = "successor_model")
    private String successorModel;

    /** Similarity grouping (e.g. {@code claude-haiku}); V11 backfilled by prefix heuristic. */
    @Column(name = "family")
    private String family;

    /** Version of the closed capability key set this row's JSONB was validated against (REQ-REG-02). */
    @Column(name = "capability_schema_version", nullable = false)
    private int capabilitySchemaVersion = 1;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "tags")
    private List<String> tags;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected RegistryModel() { }   // JPA

    public RegistryModel(UUID providerId, String modelId) {
        this.providerId = providerId;
        this.modelId = modelId;
    }

    public UUID getId()                        { return id; }
    public UUID getProviderId()                { return providerId; }
    public String getModelId()                 { return modelId; }
    public List<String> getAliases()           { return aliases; }
    public List<String> getAcceptedResponseModels() { return acceptedResponseModels == null ? List.of() : acceptedResponseModels; }
    public BigDecimal getInputPer1k()          { return inputPer1k; }
    public BigDecimal getCacheReadPer1k()      { return cacheReadPer1k; }
    public BigDecimal getCacheWritePer1k()     { return cacheWritePer1k; }
    public BigDecimal getOutputPer1k()         { return outputPer1k; }
    public Integer getContextWindow()          { return contextWindow; }
    public Integer getMaxOutput()              { return maxOutput; }
    public Integer getMaxInput()               { return maxInput; }
    public String  getContextOverflow()        { return contextOverflow; }
    public Map<String, Object> getCapabilities() { return capabilities; }
    public String getFallbackModel()           { return fallbackModel; }
    public boolean isEnabled()                 { return enabled; }
    public Instant getDeprecatedAt()           { return deprecatedAt; }
    public dev.pointsman.gateway.registry.Lifecycle getLifecycle() { return lifecycle; }
    public Instant getRetirementDate()         { return retirementDate; }
    public String getSuccessorModel()          { return successorModel; }
    public String getFamily()                  { return family; }
    public int getCapabilitySchemaVersion()    { return capabilitySchemaVersion; }
    public List<String> getTags()              { return tags; }
    public Instant getCreatedAt()              { return createdAt; }
    public Instant getUpdatedAt()              { return updatedAt; }

    public void setProviderId(UUID providerId)         { this.providerId = providerId; }
    public void setModelId(String modelId)             { this.modelId = modelId; }
    public void setAliases(List<String> aliases)       { this.aliases = aliases; }
    public void setAcceptedResponseModels(List<String> ids) { this.acceptedResponseModels = ids == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(ids); }
    public void setInputPer1k(BigDecimal inputPer1k)   { this.inputPer1k = inputPer1k; }
    public void setCacheReadPer1k(BigDecimal v)        { this.cacheReadPer1k = v; }
    public void setCacheWritePer1k(BigDecimal v)       { this.cacheWritePer1k = v; }
    public void setOutputPer1k(BigDecimal outputPer1k) { this.outputPer1k = outputPer1k; }
    public void setContextWindow(Integer contextWindow){ this.contextWindow = contextWindow; }
    public void setMaxOutput(Integer maxOutput)        { this.maxOutput = maxOutput; }
    public void setMaxInput(Integer maxInput)  { this.maxInput = maxInput; }
    public void setContextOverflow(String o)   { this.contextOverflow = o; }
    public void setCapabilities(Map<String, Object> capabilities) {
        this.capabilities = capabilities == null ? Map.of() : capabilities;
    }
    public void setFallbackModel(String fallbackModel) { this.fallbackModel = fallbackModel; }
    public void setEnabled(boolean enabled)            { this.enabled = enabled; }
    public void setDeprecatedAt(Instant deprecatedAt)  { this.deprecatedAt = deprecatedAt; }
    public void setLifecycle(dev.pointsman.gateway.registry.Lifecycle lifecycle) {
        this.lifecycle = lifecycle == null ? dev.pointsman.gateway.registry.Lifecycle.ACTIVE : lifecycle;
    }
    public void setRetirementDate(Instant retirementDate) { this.retirementDate = retirementDate; }
    public void setSuccessorModel(String successorModel)  { this.successorModel = successorModel; }
    public void setFamily(String family)                  { this.family = family; }
    public void setCapabilitySchemaVersion(int version)   { this.capabilitySchemaVersion = version; }
    public void setTags(List<String> tags)             { this.tags = tags; }
    public void touch()                                { this.updatedAt = Instant.now(); }
}
