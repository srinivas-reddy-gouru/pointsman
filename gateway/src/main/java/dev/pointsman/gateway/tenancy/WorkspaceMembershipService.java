package dev.pointsman.gateway.tenancy;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Workspace-membership mutations, with the same audit-in-transaction contract as
 * {@link dev.pointsman.gateway.identity.IdentityAdminService}: one committed mutation, one audit row.
 * Authorisation happens BEFORE this service, in {@link WorkspaceScope} at the controller — this
 * layer validates referential correctness only.
 *
 * <h2>Anti-probing on the invitee (same-org rule)</h2>
 * Only a human of the workspace's own org can be granted a role in it — a cross-org grant would
 * quietly hand org B's human a foothold in org A. An unknown account id and a foreign-org account
 * id produce the SAME {@code not_found_error}, so a member-add request can't be used to test
 * whether an account id exists in another org (the {@code KeyScope} convention, applied to bodies).
 */
@Service
public class WorkspaceMembershipService {

    private final WorkspaceMembershipRepository memberships;
    private final AdminAccountRepository accounts;
    private final AdminAuditor auditor;

    public WorkspaceMembershipService(WorkspaceMembershipRepository memberships,
                                      AdminAccountRepository accounts,
                                      AdminAuditor auditor) {
        this.memberships = memberships;
        this.accounts = accounts;
        this.auditor = auditor;
    }

    @Transactional(readOnly = true)
    public List<WorkspaceMembership> list(UUID workspaceId) {
        return memberships.findByWorkspaceId(workspaceId);
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public org.springframework.data.domain.Page<WorkspaceMembership> page(UUID workspace, int page, int size, String search) {
        var request = dev.pointsman.gateway.api.admin.AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.by("createdAt", "id"));
        return memberships.browse(workspace, search.strip().toLowerCase(java.util.Locale.ROOT), request);
    }

    @Transactional
    public WorkspaceMembership add(dev.pointsman.gateway.identity.App workspace, UUID accountId,
                                   WorkspaceRole role) {
        AdminAccount account = accounts.findById(accountId)
                .filter(a -> a.getOrgId() != null && a.getOrgId().equals(workspace.getOrgId()))
                // unknown and foreign-org look identical — no cross-org account-id oracle
                .orElseThrow(() -> AdminException.notFound("unknown account " + accountId));
        memberships.findByAccountIdAndWorkspaceId(account.getId(), workspace.getId())
                .ifPresent(existing -> {
                    throw AdminException.conflict("account " + accountId
                            + " is already a member of workspace " + workspace.getId());
                });
        WorkspaceMembership saved = memberships.save(
                new WorkspaceMembership(account.getId(), workspace.getId(), role));
        auditor.record("workspace.member.add", "APP", workspace.getId(),
                Map.of("account_id", accountId.toString(), "workspace_role", role.name()));
        return saved;
    }

    @Transactional
    public void remove(dev.pointsman.gateway.identity.App workspace, UUID accountId) {
        WorkspaceMembership membership = memberships
                .findByAccountIdAndWorkspaceId(accountId, workspace.getId())
                .orElseThrow(() -> AdminException.notFound("no such member " + accountId
                        + " in workspace " + workspace.getId()));
        memberships.delete(membership);
        auditor.record("workspace.member.remove", "APP", workspace.getId(),
                Map.of("account_id", accountId.toString()));
    }
}
