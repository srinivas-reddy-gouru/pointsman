package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.core.scope.ScopePath;

/**
 * What a {@link Guardrail} sees — the typed request (always present) and, at {@link Stage#OUTPUT},
 * the response. Working on the deserialised DTOs (not raw bytes) is what lets guardrails inspect and
 * redact per message.
 *
 * <h2>The scope path (nullable), and why the four-argument form survives</h2>
 * {@code scopePath} is the credential's place in the scope tree, so guardrail policy can resolve
 * BELOW the organisation. The per-scope-param rules and the service's effEnabled/effMode read it:
 * present → the resolver walks it; null → they resolve by the {@code tenantId} string, as always.
 *
 * <p>This record is constructed at 32 sites - 4 in main, 28 in tests. Adding a fifth component
 * naively would break all 32, which is the shape that made an earlier version of this step
 * unbuildable. So the four-argument form is kept as an explicit constructor delegating with a
 * null path: every existing site compiles and passes untouched, and only the sites that have a
 * path pass one.
 *
 * <p><b>A null path is not a defect and is not temporary.</b> It means "resolve the way this
 * request always has" - the {@code tenantId} string decides. The two entry points agree by
 * construction rather than by coincidence: a path derived from an organisation finds the same row
 * the string lookup finds, because every settings row carries the scope derived from its
 * organisation, and a path of the root alone finds no override and yields the global value, which
 * is exactly what a failed string lookup produces today.
 *
 * <p>{@code tenantId} is carried ALONGSIDE the path rather than replaced by it, deliberately: the
 * string cannot be recovered from the path (a scope id is a one-way hash of the organisation id),
 * and the cache scoping that shares this value is a separate consumer with its own obligation.
 *
 * @param stage     the stage this invocation is for
 * @param request   the (possibly already-redacted) request
 * @param response  the response — {@code null} at {@link Stage#INPUT}
 * @param tenantId  resolved tenant scope (the {@code "_anon"} placeholder until auth lands)
 * @param scopePath the credential's scope path, or {@code null} to resolve by {@code tenantId}
 */
public record GuardrailContext(Stage stage,
                               ChatCompletionRequest request,
                               ChatCompletionResponse response,
                               String tenantId,
                               ScopePath scopePath) {

    /** The pre-path form, preserved so all 32 existing construction sites keep compiling. */
    public GuardrailContext(Stage stage, ChatCompletionRequest request,
                            ChatCompletionResponse response, String tenantId) {
        this(stage, request, response, tenantId, null);
    }
}
