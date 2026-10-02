package dev.pointsman.gateway.quality;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface QualityEventRepository extends JpaRepository<QualityEvent, UUID> {

    Optional<QualityEvent> findByOrgIdAndSourceAndSourceIdentityAndExternalIdAndRevision(
            UUID orgId, QualitySource source, String sourceIdentity, String externalId, long revision);

    /** The newest revision already stored for one assessment identity, if any. */
    @Query("select max(e.revision) from QualityEvent e where e.orgId = :org and e.source = :source "
            + "and e.sourceIdentity = :identity and e.externalId = :external")
    Long maxRevision(@Param("org") UUID orgId, @Param("source") QualitySource source,
                     @Param("identity") String sourceIdentity, @Param("external") String externalId);

    /** Every event for one evidence key, bounded by the caller's page (the derivation reads them all, in pages). */
    List<QualityEvent> findByOrgIdAndEvidenceKeyOrderByIdAsc(UUID orgId, String evidenceKey, Pageable page);

    List<QualityEvent> findByOrgIdAndDecisionIdOrderByIdAsc(UUID orgId, String decisionId);

    /** Trusted events for the given profiles, newest first, bounded by the page (the exploration-count job). */
    @Query("select e from QualityEvent e where e.profileId in :profiles and e.source in :sources "
            + "order by e.ingestedAt desc")
    List<QualityEvent> trustedForProfiles(@Param("profiles") java.util.Collection<String> profiles,
                                          @Param("sources") java.util.Collection<QualitySource> sources, Pageable page);

    /** Distinct evidence keys with events, for the evidence summary (bounded by page). */
    @Query("select distinct e.evidenceKey from QualityEvent e where e.orgId = :org")
    List<String> evidenceKeys(@Param("org") UUID orgId, Pageable page);
}
