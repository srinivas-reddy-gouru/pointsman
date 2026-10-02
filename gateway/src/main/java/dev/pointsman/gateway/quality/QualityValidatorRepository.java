package dev.pointsman.gateway.quality;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface QualityValidatorRepository extends JpaRepository<QualityValidator, UUID> {

    Optional<QualityValidator> findByOrgIdAndKeyId(UUID orgId, UUID keyId);

    List<QualityValidator> findByOrgIdOrderByCreatedAtAsc(UUID orgId);
}
