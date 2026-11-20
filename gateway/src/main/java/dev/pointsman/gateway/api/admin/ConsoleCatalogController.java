package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.ModelsController;
import dev.pointsman.gateway.api.dto.ModelInfo;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.*;
import dev.pointsman.gateway.tenancy.*;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

/** Console configuration choices. Every parent/key is authorized before the caller's catalog projection runs.
 * These choices describe a configuration scope, never proof that a different API key can call a model. */
@RestController
@RequestMapping("/admin/catalog")
public class ConsoleCatalogController {
    private final ModelsController catalog;
    private final IdentityCatalogService identities;
    private final IdentityAdminService admin;
    private final ApiKeyRepository keys;
    private final WorkspaceScope workspaces;
    private final ControlPlaneAuthz authz;
    public ConsoleCatalogController(ModelsController catalog,IdentityCatalogService identities,IdentityAdminService admin,
            ApiKeyRepository keys,WorkspaceScope workspaces,ControlPlaneAuthz authz) {
        this.catalog=catalog;this.identities=identities;this.admin=admin;this.keys=keys;this.workspaces=workspaces;this.authz=authz;
    }
    @GetMapping("/page")
    public ModelsController.CatalogPage page(@RequestParam(required=false) UUID orgId,@RequestParam(required=false) UUID appId,
            @RequestParam(required=false) UUID userId,@RequestParam(required=false) UUID keyId,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size,
            @RequestParam(defaultValue="") String search,@RequestParam(defaultValue="all") String kind) {
        return catalog.catalogPageFor(scope(orgId,appId,userId,keyId),page,size,search,kind);
    }
    @GetMapping("/entry")
    public ModelInfo entry(@RequestParam String id,@RequestParam(required=false) UUID orgId,@RequestParam(required=false) UUID appId,
            @RequestParam(required=false) UUID userId,@RequestParam(required=false) UUID keyId) {
        if(id.isBlank()||id.length()>255) throw AdminException.badRequest("Invalid model ID");
        return catalog.modelFor(id,scope(orgId,appId,userId,keyId));
    }
    @PostMapping("/lookup")
    public List<ModelInfo> lookup(@RequestBody List<String> ids,@RequestParam(required=false) UUID orgId,@RequestParam(required=false) UUID appId,
            @RequestParam(required=false) UUID userId,@RequestParam(required=false) UUID keyId) {
        return catalog.lookupFor(ids,scope(orgId,appId,userId,keyId));
    }
    private IdentityBundle scope(UUID orgId,UUID appId,UUID userId,UUID keyId) {
        if(keyId!=null) {
            var key=keys.findById(keyId).orElseThrow(()->AdminException.notFound("unknown key"));
            authz.requireAtLeastOrNotFound("admin.keys.read",key.getOrgId()==null?TargetKind.ROOT:TargetKind.ORG,key.getOrgId(),
                    key.getOrgId()==null?Role.ADMIN:Role.VIEWER,
                    authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN,dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,dev.pointsman.gateway.tenancy.Role.VIEWER)
                    &&authz.oldOrgVisibilityRule(key.getOrgId()),"unknown key");
            if(orgId!=null&&!orgId.equals(key.getOrgId())||appId!=null&&!appId.equals(key.getAppId())||userId!=null&&!userId.equals(key.getUserId())) throw AdminException.notFound("unknown key");
            return identities.of(key);
        }
        if(userId!=null) {
            var user=admin.getUser(userId);
            if(user.getAppId()==null) throw AdminException.notFound("unknown user");
            var app=workspaces.requireVisible(user.getAppId());
            if(orgId!=null&&!orgId.equals(app.getOrgId())||appId!=null&&!appId.equals(app.getId())) throw AdminException.notFound("unknown user");
            orgId=app.getOrgId();appId=app.getId();
        } else if(appId!=null) {
            var app=workspaces.requireVisible(appId);
            if(orgId!=null&&!orgId.equals(app.getOrgId())) throw AdminException.notFound("unknown workspace");
            orgId=app.getOrgId();
        } else if(orgId!=null) {
            authz.requireAtLeast("admin.org.keys",TargetKind.ORG,orgId,Role.VIEWER,
                    authz.oldOwnOrgRule(orgId,dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,dev.pointsman.gateway.tenancy.Role.VIEWER));
            admin.getOrganization(orgId);
        } else {
            authz.requireAtLeast("registry.models",TargetKind.ROOT,null,Role.ADMIN,authz.oldOperatorRule());
            return IdentityBundle.allInherit(null,true,IdentityBundle.Limits.NONE);
        }
        var draft=new ApiKey("catalog-preview","catalog-preview",KeyKind.SERVICE,null);
        draft.setOrgId(orgId);draft.setAppId(appId);draft.setUserId(userId);
        draft.setScopeId(appId!=null?dev.pointsman.gateway.core.store.Derivation.appScopeId(appId):dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId));
        return identities.of(draft);
    }
}
