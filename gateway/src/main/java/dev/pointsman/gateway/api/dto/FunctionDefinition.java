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
public record FunctionDefinition(String name, String description, JsonNode parameters) {
}
