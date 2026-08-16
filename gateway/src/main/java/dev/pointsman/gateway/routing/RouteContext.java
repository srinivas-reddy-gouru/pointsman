package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;

/**
 * The per-request input a {@link RouteFilter} sees. Bundled into one type so a new filter can read new
 * fields without changing the filter signature — the extension point for tenant/key-aware filters later.
 *
 * @param request   the chat-completion request being routed
 * @param groupName the resolved group / requested model name (for diagnostics + rejection messages)
 * @param pipeline  the request's pinned pipeline state (snapshot + A\* + requires(r) + outcome) —
 *                  what {@link CapabilityFilter} narrows against and Gate 2 asserts with; null in
 *                  legacy/unit callers (see {@link PipelineContext})
 */
public record RouteContext(ChatCompletionRequest request, String groupName, PipelineContext pipeline) {

    /** Pre-pipeline shape (unit fixtures, internal callers). */
    public RouteContext(ChatCompletionRequest request, String groupName) {
        this(request, groupName, null);
    }
}
