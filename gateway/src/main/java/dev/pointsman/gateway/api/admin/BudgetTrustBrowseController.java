package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.ratelimit.BudgetAttestationService.TrustRow;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** Metadata-only browsing; no evidence calculation, attestation, replay or recovery mutation. */
@RestController
@RequestMapping("/admin/budget/trust")
public class BudgetTrustBrowseController {
    private final JdbcTemplate jdbc;
    private final ControlPlaneAuthz authz;
    public BudgetTrustBrowseController(JdbcTemplate jdbc, ControlPlaneAuthz authz) { this.jdbc=jdbc; this.authz=authz; }
    public record Page(List<TrustRow> items, long total, long inventory_total, long fenced_total, long recovering_total, int page, int size) { }
    @GetMapping("/page")
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Page page(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(defaultValue = "") String search, @RequestParam(defaultValue = "") String state) {
        authorize(); AdminPaging.browse(page,size,search,org.springframework.data.domain.Sort.unsorted());
        if (!java.util.Set.of("", "TRUSTED", "FENCED", "RECOVERING", "UNINITIALIZED").contains(state)) throw AdminException.badRequest("Unknown trust state filter");
        String needle = search.strip().toLowerCase(java.util.Locale.ROOT);
        String where = " where position(? in lower(tag)) > 0 and (? = '' or state = ?)";
        Long total = jdbc.queryForObject("select count(*) from budget_trust"+where, Long.class, needle,state,state);
        var items = jdbc.query("select tag,generation,state,activation_state,fence_reason from budget_trust"+where
                +" order by case when state = 'FENCED' then 0 else 1 end, tag limit ? offset ?",
                (rs,i) -> new TrustRow(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)), needle,state,state,size,(long)page*size);
        var counts = jdbc.queryForMap("select count(*) as inventory, coalesce(sum(case when state = 'FENCED' then 1 else 0 end),0) as fenced, coalesce(sum(case when state = 'RECOVERING' then 1 else 0 end),0) as recovering from budget_trust");
        return new Page(items,total,((Number)counts.get("inventory")).longValue(),((Number)counts.get("fenced")).longValue(),((Number)counts.get("recovering")).longValue(),page,size);
    }
    @GetMapping("/entry")
    public TrustRow entry(@RequestParam String tag) {
        authorize();
        if (tag.isBlank() || tag.length() > 255) throw AdminException.badRequest("Invalid tag");
        var rows = jdbc.query("select tag,generation,state,activation_state,fence_reason from budget_trust where tag = ?",
                (rs,i) -> new TrustRow(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)),tag);
        if (rows.isEmpty()) throw AdminException.notFound("unknown budget tag");
        return rows.getFirst();
    }
    private void authorize() { authz.requireAtLeast("admin.orgs", TargetKind.ROOT,null,Role.ADMIN,authz.oldOperatorRule()); }
}
