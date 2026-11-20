package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.ratelimit.BudgetEvidenceService;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/**
 * STEP 3, B4 (P3): HELD SETTLEMENT EVIDENCE - journal records whose settlement rows a restored database lost. They stay
 * (retried, never acknowledged) as the only evidence of that spend; this door lists them and archives one after its
 * tag was attested including it. Same floor as the trust door: root ADMIN.
 */
@RestController
@RequestMapping("/admin/budget/held")
public class BudgetHeldController {

    private final BudgetEvidenceService evidence;
    private final ControlPlaneAuthz authz;

    public BudgetHeldController(BudgetEvidenceService evidence, ControlPlaneAuthz authz) {
        this.evidence = evidence;
        this.authz = authz;
    }

    public record ArchiveRequest(@JsonProperty("evidence_ref") String evidenceRef) { }

    @GetMapping
    public List<BudgetEvidenceService.Held> list() {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return evidence.held();
    }

    @PostMapping("/{eventId}/archive")
    public BudgetEvidenceService.Archived archive(@PathVariable UUID eventId, @RequestBody ArchiveRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        try {
            return evidence.archive(eventId, request == null ? null : request.evidenceRef());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        } catch (java.util.NoSuchElementException unknown) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, unknown.getMessage());
        } catch (IllegalStateException notYet) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, notYet.getMessage());
        }
    }
}
