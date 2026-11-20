package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * The function half of an OpenAI {@link ToolDefinition}: what the model is told it may call.
 *
 * <p>{@code parameters} is a JSON Schema object and is held as a raw {@link JsonNode}. The gateway
 * makes no decision from its contents — it neither validates the schema nor reads a field out of
 * it — so modelling it would be machinery in service of nothing. Holding the node verbatim also
 * means an unknown or newer schema keyword survives the hop instead of being normalised away,
 * which is the property a pass-through actually owes its callers.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FunctionDefinition(String name, String description, JsonNode parameters,
                                 /** OpenAI structured-output strictness for this tool's schema
                                  *  (ruling R5): forwarded to OpenAI-compatible adapters, refused
                                  *  by an adapter that cannot honour it, never silently rewritten. */
                                 Boolean strict) {

    /** Pre-R5 shape: no strict flag. */
    public FunctionDefinition(String name, String description, JsonNode parameters) {
        this(name, description, parameters, null);
    }
}
