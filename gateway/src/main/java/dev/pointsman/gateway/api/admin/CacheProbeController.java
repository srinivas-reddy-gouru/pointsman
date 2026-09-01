package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * {@code POST /admin/cache/probe}: two texts in, tier verdict + similarity + threshold out —
 * the pair-probe the Control &gt; Cache page uses to make the one live-tunable value in the
 * config surface tunable with evidence. Read-only and sink-free ({@link CacheProbeService}'s
 * guarantees). ADMIN reject-gated like the guardrail dry-run: the probe evaluates global cache
 * configuration and echoes operator-typed content through the live embedder — which, when the
 * embedder is a hosted one, sends both texts to that vendor exactly as a live request would
 * (disclosed on the page, not silently different from production).
 */
@RestController
@RequestMapping("/admin/cache")
public class CacheProbeController {

    private final CacheProbeService service;
    private final ControlPlaneAuthz authz;

    public CacheProbeController(CacheProbeService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    public record ProbeRequest(String text_a, String text_b) { }

    @PostMapping("/probe")
    public CacheProbeService.ProbeResponse probe(@RequestBody ProbeRequest body) {
        authz.requireAtLeast("cache.probe", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        if (body == null || body.text_a() == null || body.text_b() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "text_a and text_b are required");
        }
        return service.probe(body.text_a(), body.text_b());
    }
}
