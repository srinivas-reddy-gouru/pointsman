package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The function half of a {@link ToolCall}: what the model actually asked to invoke.
 *
 * <p>{@code arguments} is a <strong>string</strong>, not an object, and that is OpenAI's shape
 * rather than an approximation of it — the provider emits stringified JSON there, and it is not
 * guaranteed to parse: a model can and does emit truncated or malformed argument strings, which
 * the client is expected to handle. Parsing it here would turn the provider's bad output into
 * the gateway's 500, so the string crosses verbatim and the caller decides what it means.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FunctionCall(String name, String arguments) {
}
