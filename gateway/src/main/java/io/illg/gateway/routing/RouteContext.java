package io.illg.gateway.routing;

import io.illg.gateway.api.dto.ChatCompletionRequest;

/**
 * The per-request input a {@link RouteFilter} sees. Bundled into one type so a new filter can read new
 * fields without changing the filter signature — the extension point for tenant/key-aware filters later.
 *
 * @param request   the chat-completion request being routed
 * @param groupName the resolved group / requested model name (for diagnostics + rejection messages)
 */
public record RouteContext(ChatCompletionRequest request, String groupName) {
}
