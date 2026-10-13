package dev.pointsman.gateway.quality.policy;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface QualityPolicyVersionRepository extends JpaRepository<QualityPolicyVersion, Long> {

    /** Browse metadata only: never load the large sealed document/spec/result payloads. */
    interface Summary {
        long getVersion();
        QualityPolicyVersion.Status getStatus();
        String getDocumentSha256();
        java.time.Instant getExpiresAt();
        java.time.Instant getCreatedAt();
        String getCreatedBy();
        String getReason();
        Long getRollbackOf();
    }

    @org.springframework.data.jpa.repository.Query("select v.version as version, v.status as status, v.documentSha256 as documentSha256, v.expiresAt as expiresAt, v.createdAt as createdAt, v.createdBy as createdBy, v.reason as reason, v.rollbackOf as rollbackOf"
            + " from QualityPolicyVersion v where locate(:search, lower(concat(cast(v.version as string), ' ', coalesce(v.reason, ''), ' ', coalesce(v.createdBy, '')))) > 0")
    org.springframework.data.domain.Page<Summary> browse(@org.springframework.data.repository.query.Param("search") String search, Pageable page);

    Optional<QualityPolicyVersion> findFirstByStatusOrderByVersionDesc(QualityPolicyVersion.Status status);

    @Query("select max(v.version) from QualityPolicyVersion v")
    Long maxVersion();

    List<QualityPolicyVersion> findAllByOrderByVersionDesc(Pageable page);
}
