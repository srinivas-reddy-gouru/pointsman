package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.ratelimit.BudgetAttestationService;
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
import java.util.Map;

/**
 * THE BUDGET TRUST DOOR (budget recovery design, phase 1): see which tags are fenced, and reopen one by attesting its
 * balances. Operator-only - a budget fence spans tenants' spend and its evidence is the operator's, so the floor is
 * the organisation-creation floor ({@code admin.orgs}, root ADMIN), check for check.
 */
@RestController
@RequestMapping("/admin/budget/trust")
public class BudgetTrustController {

    private final BudgetAttestationService attestation;
    private final dev.pointsman.gateway.ratelimit.BudgetEvidenceService evidence;
    private final ControlPlaneAuthz authz;

    public BudgetTrustController(BudgetAttestationService attestation,
                                 dev.pointsman.gateway.ratelimit.BudgetEvidenceService evidence, ControlPlaneAuthz authz) {
        this.attestation = attestation;
        this.evidence = evidence;
        this.authz = authz;
    }

    /** The attestation body: what the balances rest on, and one balance in micros per cost counter key. */
    public record AttestRequest(@JsonProperty("expected_generation") Long expectedGeneration,
                                @JsonProperty("evidence_ref") String evidenceRef,
                                @JsonProperty("balances") Map<String, Long> balances) { }

    /** The fence body (Step 3, B2): the generation reviewed, what shows the balance is wrong, and a short reason. */
    public record FenceRequest(@JsonProperty("expected_generation") Long expectedGeneration,
                               @JsonProperty("evidence_ref") String evidenceRef,
                               @JsonProperty("reason") String reason) { }

    @GetMapping
    public List<BudgetAttestationService.TrustRow> list() {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return attestation.list();
    }

    /** Step 3, B3: what the gateway's own durable evidence says each counter of the tag should hold (read-only). */
    @GetMapping("/{tag}/evidence")
    public dev.pointsman.gateway.ratelimit.BudgetEvidenceService.Report evidence(@PathVariable String tag) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        try {
            return evidence.report(tag);
        } catch (java.util.NoSuchElementException unknown) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, unknown.getMessage());
        }
    }

    /** Fence a TRUSTED tag so it can be corrected by attestation; idempotent on a tag already fenced. */
    @PostMapping("/{tag}/fence")
    public BudgetAttestationService.Fenced fence(@PathVariable String tag, @RequestBody FenceRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        try {
            return attestation.fence(tag, request.expectedGeneration(), request.evidenceRef(), request.reason());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        } catch (java.util.NoSuchElementException unknown) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, unknown.getMessage());
        } catch (IllegalStateException stale) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, stale.getMessage());
        }
    }

    @PostMapping("/{tag}/attest")
    public BudgetAttestationService.Attested attest(@PathVariable String tag, @RequestBody AttestRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        try {
            return attestation.attest(tag, request.expectedGeneration(), request.evidenceRef(),
                    request.balances() == null ? Map.of() : request.balances());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        } catch (java.util.NoSuchElementException unknown) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, unknown.getMessage());
        } catch (IllegalStateException notFenced) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, notFenced.getMessage());
        }
    }
}
