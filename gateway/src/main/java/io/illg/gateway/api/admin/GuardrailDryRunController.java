package io.illg.gateway.api.admin;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.tenancy.GatewayUserPrincipal;
import io.illg.gateway.tenancy.Role;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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

    public GuardrailDryRunController(GuardrailDryRunService service) {
        this.service = service;
    }

    public record DryRunRequest(List<MessageBody> messages,
                                String response_text) { }

    public record MessageBody(String role, String content) { }

    @PostMapping("/dry-run")
    public GuardrailDryRunService.DryRunResponse dryRun(@RequestBody DryRunRequest body) {
        requireAdmin();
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

    private static void requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        GatewayUserPrincipal actor = auth != null
                && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
        if (actor == null) {
            throw new AccessDeniedException("unauthenticated");
        }
        if (actor.getRole() != Role.ADMIN) {
            throw new AccessDeniedException("the dry run evaluates operator-global config");
        }
    }
}
