package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code GET /admin/routing/explain?model=...&down=p1,p2} — the fallback ladder explained by the
 * engine itself: the walk's own rung derivation, live breaker/cooldown reads, and the operator's
 * down-hypothesis applied as an overlay ({@link RoutingExplainService}). Read-only; nothing is
 * dispatched and nothing real changes. ADMIN reject-gated like the other explain surfaces — it
 * evaluates global routing configuration and live health state.
 */
@RestController
@RequestMapping("/admin/routing")
public class RoutingExplainController {

    private final RoutingExplainService service;
    private final ControlPlaneAuthz authz;

    public RoutingExplainController(RoutingExplainService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/explain")
    public RoutingExplainService.ExplainResponse explain(
            @RequestParam(name = "model", required = false) String model,
            @RequestParam(name = "down", required = false) String down) {
        authz.requireAtLeast("routing.explain", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        if (model == null || model.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "model is required");
        }
        Set<String> downProviders = down == null || down.isBlank() ? Set.of()
                : Arrays.stream(down.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
        return service.explain(model.trim(), downProviders);
    }
}
