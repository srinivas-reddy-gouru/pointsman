package dev.pointsman.gateway.cache;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One sampled cache hit — the raw material for offline false-positive grading (a bad hit is a 200
 * with a wrong answer; only sampling + grading can see it). Written asynchronously by
 * {@link CacheHitSampleRecorder} on a configurable fraction of hits.
 *
 * <p><b>Content-free by default:</b> {@code prompt}/{@code response} stay {@code null} unless
 * {@code pointsman.cache.debug-sample-content} is explicitly on for a debugging window — this table must
 * never become a PII store. Column types mirror {@code V4__cache_hit_samples.sql} exactly so
 * {@code ddl-auto: validate} accepts the Flyway schema.
 */
@Entity
@Table(name = "cache_hit_samples", indexes = {
        @Index(name = "idx_cache_hit_samples_occurred", columnList = "occurred_at"),
        @Index(name = "idx_cache_hit_samples_type", columnList = "hit_type, occurred_at")
})
public class CacheHitSample {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "tenant_id", updatable = false)
    private String tenantId;

    @Column(updatable = false)
    private String modality;

    @Column(name = "cache_id", updatable = false)
    private String cacheId;

    @Column(updatable = false)
    private Double similarity;

    @Column(name = "threshold_at_hit", updatable = false)
    private Double thresholdAtHit;

    @Column(name = "hit_type", nullable = false, updatable = false)
    private String hitType;

    @Column(updatable = false)
    private String model;

    @Column(updatable = false)
    private String prompt;

    @Column(updatable = false)
    private String response;

    protected CacheHitSample() {
    }

    public CacheHitSample(String tenantId, String modality, String cacheId, Double similarity,
                          Double thresholdAtHit, String hitType, String model,
                          String prompt, String response) {
        this.occurredAt = Instant.now();
        this.tenantId = tenantId;
        this.modality = modality;
        this.cacheId = cacheId;
        this.similarity = similarity;
        this.thresholdAtHit = thresholdAtHit;
        this.hitType = hitType;
        this.model = model;
        this.prompt = prompt;
        this.response = response;
    }

    public UUID getId() { return id; }
    public Instant getOccurredAt() { return occurredAt; }
    public String getTenantId() { return tenantId; }
    public String getModality() { return modality; }
    public String getCacheId() { return cacheId; }
    public Double getSimilarity() { return similarity; }
    public Double getThresholdAtHit() { return thresholdAtHit; }
    public String getHitType() { return hitType; }
    public String getModel() { return model; }
    public String getPrompt() { return prompt; }
    public String getResponse() { return response; }
}
