package dev.pointsman.gateway.tenancy;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.UUID;

/** Spring Data repository for the {@link AdminAuditEvent} trail + the paged admin read query. */
public interface AdminAuditEventRepository extends JpaRepository<AdminAuditEvent, UUID> {

    /** The audit listing: optionally narrowed to one target id and/or a lower time bound. */
    @Query("select e from AdminAuditEvent e "
            + "where (:target is null or e.targetId = :target) "
            + "and (:since is null or e.occurredAt >= :since) "
            + "order by e.occurredAt desc")
    Page<AdminAuditEvent> search(@Param("target") String target, @Param("since") Instant since,
                                 Pageable pageable);
}
