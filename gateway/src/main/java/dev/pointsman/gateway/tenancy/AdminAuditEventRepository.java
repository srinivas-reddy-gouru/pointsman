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

    /**
     * The audit listing: optionally narrowed to one target id and/or a lower time bound.
     *
     * <p>The time bound is UNCONDITIONAL - the caller substitutes {@link Instant#EPOCH} for an
     * absent filter - because Postgres cannot type a null Instant bind inside an
     * "(:x is null or ...)" guard ("could not determine data type of parameter"). H2 types it
     * happily, which is how this door shipped 502ing its own default shape and no green estate
     * noticed: the bare listing had NEVER worked on the production database until the
     * live-Postgres pin (AdminAuditQueryPostgresTest) reproduced it. Same gotcha, same fix as
     * UsageEventRepository.pageForOrg. The String null-guard on target is fine - the trap is
     * specifically temporal types.
     */
    @Query("select e from AdminAuditEvent e "
            + "where (:target is null or e.targetId = :target) "
            + "and e.occurredAt >= :since "
            + "order by e.occurredAt desc")
    Page<AdminAuditEvent> search(@Param("target") String target, @Param("since") Instant since,
                                 Pageable pageable);

    /** The absent-filter sentinel, named so the door reads as what it means. */
    Instant NO_LOWER_BOUND = Instant.EPOCH;
}
