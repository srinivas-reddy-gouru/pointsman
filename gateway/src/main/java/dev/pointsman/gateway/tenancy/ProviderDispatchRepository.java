package dev.pointsman.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/**
 * Spring Data repository for {@link ProviderDispatch} (V52): one row per physical provider send.
 * {@link #existsByDispatchId} is the replay guard, the same check-then-insert the usage journal uses
 * for {@code usage_events.event_id}, backed by the unique index on {@code dispatch_id}.
 */
public interface ProviderDispatchRepository extends JpaRepository<ProviderDispatch, Long> {

    /** Bounded operator read, correlated by server request identity AND tenant. */
    org.springframework.data.domain.Slice<ProviderDispatch> findByRequestIdAndOrgIdOrderBySequenceNo(
            UUID requestId, UUID orgId, org.springframework.data.domain.Pageable pageable);

    boolean existsByDispatchId(UUID dispatchId);

    /** Every send for one client request, in send order. */
    List<ProviderDispatch> findByRequestIdOrderBySequenceNo(UUID requestId);
}
