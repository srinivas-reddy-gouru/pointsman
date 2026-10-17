package dev.pointsman.gateway.quality.adjudication;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface QualityEpochRepository extends JpaRepository<QualityEpoch, UUID> {

    /** Browse metadata only: never load the large sealed document/spec/result payloads. */
    interface Summary {
        UUID getId();
        String getProfileId();
        QualityEpoch.Status getStatus();
        String getSpecSha256();
        String getCorpusSha256();
        boolean getIllustrative();
        boolean getRespecifiedAfterLook();
        int getPriorLooks();
        java.time.Instant getRegisteredAt();
        String getRegisteredBy();
        java.time.Instant getAdjudicatedAt();
        String getResultStatus();
        String getBatchSha256();
    }

    @org.springframework.data.jpa.repository.Query("select e.id as id, e.profileId as profileId, e.status as status, e.specSha256 as specSha256, e.corpusSha256 as corpusSha256, e.illustrative as illustrative, e.respecifiedAfterLook as respecifiedAfterLook, e.priorLooks as priorLooks, e.registeredAt as registeredAt, e.registeredBy as registeredBy, e.adjudicatedAt as adjudicatedAt, e.resultStatus as resultStatus, e.batchSha256 as batchSha256"
            + " from QualityEpoch e where locate(:search, lower(concat(e.profileId, ' ', cast(e.id as string)))) > 0")
    org.springframework.data.domain.Page<Summary> browse(@org.springframework.data.repository.query.Param("search") String search, Pageable page);

    Optional<QualityEpoch> findBySpecSha256(String specSha256);

    long countByProfileIdAndCorpusSha256AndStatus(String profileId, String corpusSha256, QualityEpoch.Status status);

    List<QualityEpoch> findByProfileIdOrderByRegisteredAtDesc(String profileId, Pageable page);

    /** Keyset page (by id) over a profile's epochs in one status: stable while epochs register or finalize. */
    List<QualityEpoch> findTop200ByProfileIdAndStatusAndIdGreaterThanOrderByIdAsc(String profileId,
                                                                                  QualityEpoch.Status status, UUID after);

    List<QualityEpoch> findAllByOrderByRegisteredAtDesc(Pageable page);
}
