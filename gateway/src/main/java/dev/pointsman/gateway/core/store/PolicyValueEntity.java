package dev.pointsman.gateway.core.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.core.policy.PolicyKey;
import dev.pointsman.gateway.core.policy.PolicySubject;
import dev.pointsman.gateway.core.policy.PolicyValue;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * One policy-value row (V38). The domain record lives in {@code core.policy}, framework-free;
 * this entity is its storage shape and the ONLY place the two meet
 * ({@link #fromDomain}/{@link #toDomain}).
 *
 * <p>{@code value} is TEXT holding JSON, the V30 decision inherited for the V30 reasons (H2
 * fast suite vs Postgres migration parity; nothing queries INTO it). For {@code allowed_models}
 * it serializes as a SORTED array - one set, one stored spelling.
 *
 * <p>{@code toDomain} runs THROUGH the record's constructor and the closed vocabularies
 * ({@link PolicyKey#fromWire}, {@link PolicySubject#fromWire}), so a hand-edited row with an
 * unknown key, a blank entry, or a subject shape the CHECK constraint would have refused is
 * rejected at load rather than acted on.
 */
@Entity
@Table(name = "policy_value")
public class PolicyValueEntity {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "scope_id", nullable = false)
    private UUID scopeId;

    @Column(name = "subject_kind", nullable = false)
    private String subjectKind;

    @Column(name = "subject_id")
    private UUID subjectId;

    // KEY and VALUE are reserved words in H2 2.x, which builds this table from these
    // annotations (ddl-auto) while Postgres runs V38. Quoting keeps the ruled column names
    // working on both engines without touching the shared H2 URL (a fixture every test rides).
    @Column(name = "\"key\"", nullable = false)
    private String key;

    @Column(name = "\"value\"", nullable = false)
    private String value;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "created_by")
    private UUID createdBy;

    protected PolicyValueEntity() {
    }

    public static PolicyValueEntity fromDomain(PolicyValue policy, UUID createdBy, Instant at) {
        PolicyValueEntity e = new PolicyValueEntity();
        e.id = policy.id();
        e.scopeId = policy.scopeId();
        e.subjectKind = policy.subjectKind().wireName();
        e.subjectId = policy.subjectId();
        e.key = policy.key().wireName();
        e.value = writeValue(policy.value());
        e.createdAt = at;
        e.createdBy = createdBy;
        return e;
    }

    public PolicyValue toDomain() {
        return new PolicyValue(id, scopeId, PolicySubject.fromWire(subjectKind), subjectId,
                PolicyKey.fromWire(key), readValue(value));
    }

    public UUID getId() {
        return id;
    }

    public UUID getScopeId() {
        return scopeId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public UUID getCreatedBy() {
        return createdBy;
    }

    /** Package-visible ON PURPOSE: CoreProjector's dual-write (Arc D step 2) must produce the
     *  byte-identical spelling this entity stores, and one function is how two writers stay one
     *  spelling - the M-V39-SPELLING-AGREES discipline, enforced by sharing rather than by
     *  restating. */
    static String writeValue(Set<String> value) {
        try {
            return JSON.writeValueAsString(new TreeSet<>(value));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a set of strings failed to serialize", e);
        }
    }

    private static Set<String> readValue(String stored) {
        try {
            List<String> entries = JSON.readValue(stored,
                    JSON.getTypeFactory().constructCollectionType(List.class, String.class));
            return Set.copyOf(entries);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "policy value column does not parse as a JSON string array: " + stored, e);
        }
    }
}
