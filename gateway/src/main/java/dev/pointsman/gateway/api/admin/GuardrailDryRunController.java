package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * UX-3 — {@code POST /admin/guardrails/dry-run}: a test prompt through the chain, per-rule
 * "would" verdicts, no side effects (the three guarantees live in
 * {@link GuardrailDryRunService}'s Javadoc and the trace's fine print). ADMIN reject-gated —
 * the dry-run evaluates GLOBAL-effective config and echoes operator-typed content back.
 */
@RestController
@RequestMapping("/admin/guardrails")
public class GuardrailDryRunController {

    private final GuardrailDryRunService service;
    private final ControlPlaneAuthz authz;

    public GuardrailDryRunController(GuardrailDryRunService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    public record DryRunRequest(List<MessageBody> messages,
                                String response_text) { }

    public record MessageBody(String role, String content) { }

    @PostMapping("/dry-run")
    public GuardrailDryRunService.DryRunResponse dryRun(@RequestBody DryRunRequest body) {
        // Operator-only NOT because tenants should not have this tool - they configure their
        // own guardrails and need a way to check what their configuration does - but because
        // the endpoint cannot answer their question yet: it evaluates the GLOBAL configuration
        // only (the v1 ruling; the page's scope selector is wired to nothing). A tenant would
        // see a trace of the global rules, miss their own tightenings, and trust a result that
        // describes someone else's configuration - worse than no access. Tenant-scoped dry-run
        // is scheduled work: docs/project/plans/migration-plan.md, immediately after the migration.
        authz.requireAtLeast("guardrail.dry-run", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        if (body == null || body.messages() == null || body.messages().isEmpty()
                || body.messages().stream().anyMatch(m -> m.content() == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "messages: a non-empty list of {role, content} is required");
        }
        List<ChatMessage> messages = body.messages().stream()
                .map(m -> new ChatMessage(m.role() == null ? "user" : m.role(), m.content()))
                .toList();
        return service.run(messages, body.response_text());
    }

}
