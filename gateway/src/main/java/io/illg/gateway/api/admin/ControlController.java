package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.api.admin.ControlEffectiveService.EffectiveConfig;
import io.illg.gateway.guardrail.settings.GuardrailSettingsService;
import io.illg.gateway.guardrail.settings.GuardrailSettingsService.SettingWrite;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * {@code /admin/control/*} (ADMIN-only): the honest control surface.
 * <ul>
 *   <li>{@code GET /effective} (P5a) — the four domains' live effective config with provenance
 *       and mutability; read-only by design.</li>
 *   <li>{@code PUT /guardrails/{rule_key}} (P5b) — write a guardrail rule's DB-truth cheap facets
 *       (enabled / mode / params). Validated, one transaction + one audit, snapshot swaps after
 *       commit → the next request sees it (no restart). Regex patterns are NOT writable here.</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin/control")
@PreAuthorize("hasRole('ADMIN')")
public class ControlController {

    private final ControlEffectiveService effective;
    private final GuardrailSettingsService guardrails;

    public ControlController(ControlEffectiveService effective, GuardrailSettingsService guardrails) {
        this.effective = effective;
        this.guardrails = guardrails;
    }

    @GetMapping("/effective")
    public EffectiveConfig effective() {
        return effective.collect();
    }

    public record GuardrailSettingRequest(boolean enabled, String mode,
                                          Map<String, Object> params) { }

    @PutMapping("/guardrails/{ruleKey}")
    public ResponseEntity<Void> updateGuardrail(@PathVariable("ruleKey") String ruleKey,
                                                @RequestBody GuardrailSettingRequest req) {
        guardrails.update(ruleKey, new SettingWrite(req.enabled(), req.mode(), req.params()));
        return ResponseEntity.noContent().build();
    }
}
