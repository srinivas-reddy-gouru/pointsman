package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One entry of the OpenAI {@code tools} array — a capability the client offers the model.
 *
 * <p>{@code type} is {@code "function"} for every tool OpenAI defines today. It is kept as a
 * plain string rather than an enum for the reason the read path everywhere in this codebase is
 * tolerant: a newer client sending a type this build has never heard of must still round-trip
 * through the gateway, and an enum would reject the request at deserialization on the gateway's
 * behalf — a decision the gateway has no standing to make about a field it does not act on.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ToolDefinition(String type, FunctionDefinition function) {
}
