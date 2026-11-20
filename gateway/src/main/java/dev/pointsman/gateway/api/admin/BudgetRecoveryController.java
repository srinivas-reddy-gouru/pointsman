package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.ratelimit.BudgetRecoveryBoundary;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * THE RECOVERY BOUNDARY DOOR (batch 45, P1): list the recorded restore / counter-loss boundaries, and close one. Closing
 * stops a boundary from holding tags first seen later (for example a counter-store loss on a database that was NOT
 * restored); it never reopens a tag the boundary already held - only attestation ({@link BudgetTrustController}) does.
 * Operator-only, on the same floor as attestation.
 */
@RestController
@RequestMapping("/admin/budget/recovery")
public class BudgetRecoveryController {

    private final BudgetRecoveryBoundary boundary;
    private final ControlPlaneAuthz authz;
    private final AdminAuditor auditor;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public BudgetRecoveryController(BudgetRecoveryBoundary boundary, ControlPlaneAuthz authz, AdminAuditor auditor,
                                    org.springframework.transaction.support.TransactionTemplate tx) {
        this.boundary = boundary;
        this.authz = authz;
        this.auditor = auditor;
        this.tx = tx;
    }

    public record CloseRequest(@JsonProperty("reason") String reason) { }

    @GetMapping
    public List<BudgetRecoveryBoundary.Boundary> list() {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return boundary.list();
    }

    @PostMapping("/{id}/close")
    public BudgetRecoveryBoundary.Boundary close(@PathVariable UUID id, @RequestBody CloseRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String by = auth != null && auth.getName() != null ? auth.getName() : "system";
        try {
            // the close and its audit row commit together, as attestation's do
            return tx.execute(status -> {
                BudgetRecoveryBoundary.Boundary closed = boundary.close(id, by, request == null ? null : request.reason())
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such recovery boundary"));
                auditor.record("budget.recovery.close", "budget_recovery_boundary", id,
                        Map.of("reason", closed.closedReason(), "source", closed.source(),
                                "effect", "tags first seen later start TRUSTED; tags already held stay held"));
                return closed;
            });
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        } catch (IllegalStateException closedAlready) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, closedAlready.getMessage());
        }
    }
}
