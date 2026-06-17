package io.illg.gateway.guardrail;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;

/**
 * What a {@link Guardrail} sees — the typed request (always present) and, at {@link Stage#OUTPUT},
 * the response. Working on the deserialised DTOs (not raw bytes) is what lets guardrails inspect and
 * redact per message.
 *
 * @param stage    the stage this invocation is for
 * @param request  the (possibly already-redacted) request
 * @param response the response — {@code null} at {@link Stage#INPUT}
 * @param tenantId resolved tenant scope (the {@code "_anon"} placeholder until auth lands)
 */
public record GuardrailContext(Stage stage,
                               ChatCompletionRequest request,
                               ChatCompletionResponse response,
                               String tenantId) { }
