package dev.pointsman.gateway.quality.adjudication;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface QualityEpochRepository extends JpaRepository<QualityEpoch, UUID> {

    Optional<QualityEpoch> findBySpecSha256(String specSha256);

    long countByProfileIdAndCorpusSha256AndStatus(String profileId, String corpusSha256, QualityEpoch.Status status);

    List<QualityEpoch> findByProfileIdOrderByRegisteredAtDesc(String profileId, Pageable page);

    List<QualityEpoch> findAllByOrderByRegisteredAtDesc(Pageable page);
}
