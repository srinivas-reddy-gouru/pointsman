package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.store.CoreStore;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** Additive authoring reads. Authorization is exactly the scope door's tree gate; legacy reads remain compatible. */
@RestController
@RequestMapping("/admin/scopes")
@Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class ScopeBrowseController {
    private final ScopeAdminController door;
    private final CoreStore store;
    private final NamedParameterJdbcTemplate jdbc;
    public ScopeBrowseController(ScopeAdminController door,CoreStore store,JdbcTemplate jdbc) {
        this.door=door;this.store=store;this.jdbc=new NamedParameterJdbcTemplate(jdbc);
    }
    public record Page(List<Map<String,Object>> items,long total,int page,int size) { }
    private Map<String,Object> params(UUID id,int page,int size,String search) {
        door.requireAtScope(id,Role.VIEWER);
        AdminPaging.browse(page,size,search,org.springframework.data.domain.Sort.unsorted());
        var p=new HashMap<String,Object>();p.put("scope",id);p.put("size",size);p.put("offset",(long)page*size);
        p.put("search",search.strip().toLowerCase(Locale.ROOT));return p;
    }
    private List<Map<String,Object>> rows(String sql,Map<String,Object> params) {
        return jdbc.queryForList(sql,params).stream().map(row->{
            Map<String,Object> normalized=new LinkedHashMap<>();
            row.forEach((k,v)->normalized.put(k.toLowerCase(Locale.ROOT),v instanceof java.sql.Timestamp t?t.toInstant():v));
            return normalized;
        }).toList();
    }
    @GetMapping("/{id}/grants/page")
    public Page grants(@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size,@RequestParam(defaultValue="") String search) {
        var p=params(id,page,size,search);
        String where=" from grants where scope_id=:scope and revoked_at is null and position(:search in lower(concat(cast(principal_id as varchar),' ',role))) > 0";
        return new Page(rows("select id,principal_id,scope_id,role,expires_at,granted_by,created_at"+where+" order by created_at,id limit :size offset :offset",p),
                jdbc.queryForObject("select count(*)"+where,p,Long.class),page,size);
    }
    @GetMapping("/{id}/policy/page")
    public Page policies(@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size,@RequestParam(defaultValue="") String search) {
        var p=params(id,page,size,search);
        String where=" from policy_value where scope_id=:scope and position(:search in lower(concat(subject_kind,' ',coalesce(cast(subject_id as varchar),''),' ',\"key\"))) > 0";
        return new Page(rows("select id,scope_id,subject_kind,subject_id,\"key\",created_at"+where+" order by created_at,id limit :size offset :offset",p),
                jdbc.queryForObject("select count(*)"+where,p,Long.class),page,size);
    }
    @GetMapping("/{id}/policy/entry/{policyId}")
    public ScopeAdminController.PolicyResponse policy(@PathVariable UUID id,@PathVariable UUID policyId) {
        door.requireAtScope(id,Role.VIEWER);
        return store.findPolicyValue(policyId).filter(r->r.policy().scopeId().equals(id)).map(ScopeAdminController.PolicyResponse::from)
                .orElseThrow(()->AdminException.notFound("unknown policy"));
    }
    @GetMapping("/{id}/limits/summary")
    public ScopeAdminController.PreviewResponse summary(@PathVariable UUID id) {
        door.requireAtScope(id,Role.VIEWER);
        var details=store.scopePathDetails(id);
        var p=Map.<String,Object>of("scopes",details.stream().map(CoreStore.ScopeDetails::id).toList());
        // Same minimum-per-amount explanation as the legacy preview; ties prefer the nearest level.
        var bindings=jdbc.query("select * from (select r.id,r.scope_id,r.amount,r.budget,s.name,row_number() over(partition by r.amount order by r.budget,s.depth desc,r.id) as rn from limit_rules r join scopes s on s.id=r.scope_id where r.scope_id in (:scopes) and r.action_applies_to='SCOPE') ranked where rn=1 order by amount",p,
                (rs,n)->new ScopeAdminController.PreviewBinding(rs.getString("amount"),rs.getObject("scope_id",UUID.class),rs.getObject("id",UUID.class),rs.getBigDecimal("budget").stripTrailingZeros().toPlainString(),rs.getString("name")));
        return new ScopeAdminController.PreviewResponse(details.reversed().stream().map(d->new ScopeAdminController.PreviewLevel(d.id(),d.kind().name(),d.name(),d.depth(),List.of())).toList(),bindings);
    }
    @GetMapping("/{id}/rules/page")
    public Page rules(@PathVariable UUID id,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size,@RequestParam(defaultValue="") String search) {
        var p=params(id,page,size,search);p.put("scopes",store.scopePathDetails(id).stream().map(CoreStore.ScopeDetails::id).toList());
        String where=" from limit_rules r join scopes s on s.id=r.scope_id where r.scope_id in (:scopes) and position(:search in lower(concat(cast(r.id as varchar),' ',r.amount,' ',r.action,' ',s.name))) > 0";
        return new Page(rows("select r.id,r.scope_id,s.name as scope_name,r.applies_when,r.count_by,r.amount,r.budget as \"value\",r.action,r.action_applies_to as subject,concat(r.window_kind,' ',r.window_count,' ',r.window_unit) as \"window\""+where+" order by s.depth desc,r.id limit :size offset :offset",p),
                jdbc.queryForObject("select count(*)"+where,p,Long.class),page,size);
    }
}
