package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;

/**
 * The per-request input a {@link RouteFilter} sees. Bundled into one type so a new filter can read new
 * fields without changing the filter signature — the extension point for tenant/key-aware filters later.
 *
 * @param request    the chat-completion request being routed
 * @param groupName  the resolved group / requested model name (for diagnostics + rejection messages)
 * @param pipeline   the request's pinned pipeline state (snapshot + A\* + requires(r) + outcome) -
 *                   what {@link CapabilityFilter} narrows against and Gate 2 asserts with; null in
 *                   legacy/unit callers (see {@link PipelineContext})
 * @param directives the caller's parsed routing directives (X-Route-Mode et al.) - what lets a
 *                   filter honour consistency mode BEFORE the attempt, not only in the ladder;
 *                   null in legacy/unit callers (filters then behave as if availability mode)
 */
public record RouteContext(ChatCompletionRequest request, String groupName, PipelineContext pipeline,
                           dev.pointsman.gateway.api.RouteDirectives directives) {

    /** Pre-pipeline shape (unit fixtures, internal callers). */
    public RouteContext(ChatCompletionRequest request, String groupName) {
        this(request, groupName, null, null);
    }

    /** Pre-directives shape (unit fixtures, internal callers). */
    public RouteContext(ChatCompletionRequest request, String groupName, PipelineContext pipeline) {
        this(request, groupName, pipeline, null);
    }
}
