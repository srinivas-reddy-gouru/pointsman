package io.illg.gateway.api.admin;

import io.illg.gateway.api.admin.ControlEffectiveService.EffectiveConfig;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * P5a — {@code GET /admin/control/effective} (ADMIN-only): the four control domains' live
 * effective configuration with per-entry provenance and mutability. Read-only by design —
 * the honest surface under the Control pages; editing lives only where the DB is truth.
 */
@RestController
@RequestMapping("/admin/control")
@PreAuthorize("hasRole('ADMIN')")
public class ControlController {

    private final ControlEffectiveService effective;

    public ControlController(ControlEffectiveService effective) {
        this.effective = effective;
    }

    @GetMapping("/effective")
    public EffectiveConfig effective() {
        return effective.collect();
    }
}
