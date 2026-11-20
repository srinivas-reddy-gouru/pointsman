package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** Bounded exact-name reads for complete local onboarding plans; never download login password hashes. */
@RestController
@RequestMapping("/admin/lookup")
public class IdentityLookupController {
    private final OrganizationRepository orgs;
    private final AdminAccountRepository accounts;
    private final ControlPlaneAuthz authz;
    private final dev.pointsman.gateway.identity.UserRepository users;
    private final dev.pointsman.gateway.tenancy.WorkspaceScope workspaces;
    public IdentityLookupController(OrganizationRepository orgs, AdminAccountRepository accounts, ControlPlaneAuthz authz,dev.pointsman.gateway.identity.UserRepository users,dev.pointsman.gateway.tenancy.WorkspaceScope workspaces) {
        this.users=users;this.workspaces=workspaces;this.orgs = orgs; this.accounts = accounts; this.authz = authz;
    }
    @PostMapping("/organizations")
    @Transactional(readOnly = true)
    public List<OrganizationRepository.NameRow> organizations(@RequestBody List<String> names) {
        authorize(); validate(names);
        if (names.isEmpty()) return List.of();
        var result = orgs.lookupNames(names.stream().map(n -> n.strip().toLowerCase(java.util.Locale.ROOT)).distinct().toList(), PageRequest.of(0, 1000, Sort.by("name", "id")));
        if (result.getTotalElements() > 1000) throw AdminException.badRequest("Too many ambiguous organization names; use smaller batches");
        return result.getContent();
    }
    @PostMapping("/organization-ids")
    @Transactional(readOnly = true)
    public List<String> organizationIds(@RequestBody List<String> ids) {
        authorize(); validate(ids);
        try { return orgs.findAllById(ids.stream().distinct().map(java.util.UUID::fromString).toList()).stream().map(o -> o.getId().toString()).toList(); }
        catch (IllegalArgumentException invalid) { throw AdminException.badRequest("Use exact organization UUIDs"); }
    }
    @PostMapping("/accounts")
    @Transactional(readOnly = true)
    public List<AdminAccountRepository.NameRow> accounts(@RequestBody List<String> usernames) {
        authorize(); validate(usernames);
        if (usernames.isEmpty()) return List.of();
        return accounts.lookupNames(usernames.stream().distinct().toList());
    }
    @PostMapping("/workspaces/{id}/users")
    @Transactional(readOnly=true)
    public List<dev.pointsman.gateway.identity.UserRepository.EmailRow> users(@PathVariable java.util.UUID id,@RequestBody List<String> emails) {
        workspaces.requireVisible(id);validate(emails);if(emails.isEmpty()) return List.of();
        var found=users.lookupEmails(id,emails.stream().map(e->e.strip().toLowerCase(java.util.Locale.ROOT)).distinct().toList(),PageRequest.of(0,1000,Sort.by("email","id")));
        if(found.getTotalElements()>1000) throw AdminException.badRequest("Ambiguous duplicate users; reduce lookup size");
        return found.getContent();
    }
    private void authorize() { authz.requireAtLeast("admin.users", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule()); }
    private static void validate(List<String> values) {
        if (values == null || values.size() > 1000 || values.stream().anyMatch(v -> v == null || v.length() > 255)) {
            throw AdminException.badRequest("Provide at most 1000 names, each at most 255 characters");
        }
    }
}
