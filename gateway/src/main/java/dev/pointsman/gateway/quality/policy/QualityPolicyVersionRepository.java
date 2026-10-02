package dev.pointsman.gateway.quality.policy;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface QualityPolicyVersionRepository extends JpaRepository<QualityPolicyVersion, Long> {

    Optional<QualityPolicyVersion> findFirstByStatusOrderByVersionDesc(QualityPolicyVersion.Status status);

    @Query("select max(v.version) from QualityPolicyVersion v")
    Long maxVersion();

    List<QualityPolicyVersion> findAllByOrderByVersionDesc(Pageable page);
}
