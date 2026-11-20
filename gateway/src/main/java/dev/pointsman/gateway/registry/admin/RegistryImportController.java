package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.registry.admin.RegistryImportService.ImportDocument;
import dev.pointsman.gateway.registry.admin.RegistryImportService.ImportPlan;
import dev.pointsman.gateway.registry.admin.RegistryImportService.ImportResult;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The API/UI door onto {@link RegistryImportService} — ADMIN-only like the rest of the registry
 * control plane. {@code dry_run=true} returns the PLAN and changes nothing; {@code dry_run=false}
 * applies atomically or (any error entry) applies NOTHING and returns the plan with 400.
 * {@code GET /export} is the same canonical document from live rows — credential REFS only, by
 * grammar, and {@code extra_headers} VALUES redacted to key + change digest ({@code
 * HeaderRedaction}): an export is a file operators commit to git, so it never carries a header
 * value out; a header-carrying export therefore cannot round-trip (ruled — the sentinel is
 * refused on re-import with a steer to re-enter the value).
 */
@RestController
@RequestMapping("/admin/registry")
public class RegistryImportController {

    private static final String GATE = "registry.import";

    private final RegistryImportService imports;
    private final ControlPlaneAuthz authz;

    public RegistryImportController(RegistryImportService imports, ControlPlaneAuthz authz) {
        this.imports = imports;
        this.authz = authz;
    }

    public record ImportResponse(@JsonProperty("dry_run") boolean dryRun,
                                 boolean applied,
                                 ImportPlan plan,
                                 @JsonProperty("registry_version") long registryVersion) { }

    @PostMapping(value = "/import", consumes = {"application/json", "application/yaml",
            "application/x-yaml", "text/yaml", "text/plain"})
    public ResponseEntity<ImportResponse> importDocument(
            @RequestBody String raw,
            @RequestParam(name = "dry_run", defaultValue = "false") boolean dryRun) {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        ImportDocument doc = imports.parse(raw);
        if (dryRun) {
            return ResponseEntity.ok(new ImportResponse(true, false, imports.plan(doc),
                    imports.currentVersion()));
        }
        ImportResult result = imports.apply(doc, "api");
        ImportResponse body = new ImportResponse(false, result.applied(), result.plan(),
                result.registryVersion());
        return result.applied() ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
    }

    @GetMapping("/export")
    public ImportDocument export() {
        authz.requireAtLeast(GATE, TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return imports.export();
    }
}
