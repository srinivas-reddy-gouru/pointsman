package dev.pointsman.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WorkspaceMembershipRepository extends JpaRepository<WorkspaceMembership, UUID> {

    @org.springframework.data.jpa.repository.Query("select m from WorkspaceMembership m where m.workspaceId = :workspace and locate(:search, lower(concat(cast(m.accountId as string), ' ', cast(m.workspaceRole as string)))) > 0")
    org.springframework.data.domain.Page<WorkspaceMembership> browse(@org.springframework.data.repository.query.Param("workspace") UUID workspace,
            @org.springframework.data.repository.query.Param("search") String search, org.springframework.data.domain.Pageable page);

    /** Who is in workspace X — member management + the workspace side of the scoping gate. */
    List<WorkspaceMembership> findByWorkspaceId(UUID workspaceId);

    /** Which workspaces does this human belong to — {@code /admin/auth/me} + the actor side of the gate. */
    List<WorkspaceMembership> findByAccountId(UUID accountId);

    /** The single grant (one row per pair, DB-enforced) — the scoping gate's point lookup. */
    Optional<WorkspaceMembership> findByAccountIdAndWorkspaceId(UUID accountId, UUID workspaceId);
}
