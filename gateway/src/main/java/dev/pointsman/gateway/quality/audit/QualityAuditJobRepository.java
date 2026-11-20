package dev.pointsman.gateway.quality.audit;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface QualityAuditJobRepository extends JpaRepository<QualityAuditJob, UUID> {

    List<QualityAuditJob> findByProfileIdAndSelectedAtGreaterThanEqualAndSelectedAtLessThanOrderBySelectedAtAsc(
            String profileId, Instant from, Instant to, Pageable page);

    long countByProfileIdAndSelectedAtGreaterThanEqualAndSelectedAtLessThan(String profileId, Instant from, Instant to);

    @Query("select j.status, count(j) from QualityAuditJob j group by j.status")
    List<Object[]> countByStatus();

    @Modifying
    @Query("update QualityAuditJob j set j.status = :next, j.reason = :reason, j.updatedAt = :now "
            + "where j.status in :from and j.selectedAt < :before")
    int bulkTransition(@Param("from") Collection<QualityAuditJob.Status> from, @Param("next") QualityAuditJob.Status next,
                       @Param("reason") String reason, @Param("before") Instant before, @Param("now") Instant now);

    @Modifying
    @Query("delete from QualityAuditJob j where j.updatedAt < :before and j.status in :finished")
    int purge(@Param("finished") Collection<QualityAuditJob.Status> finished, @Param("before") Instant before);
}
