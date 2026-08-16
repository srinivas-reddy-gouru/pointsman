package dev.pointsman.gateway.api.dto;

import java.util.List;

/**
 * Response envelope for {@code GET /v1/models}.
 *
 * <p>Matches the OpenAI list-response shape:
 * <pre>
 * { "object": "list", "data": [ { "id": "gpt-4o-mini", ... }, ... ] }
 * </pre>
 */
public record ModelListResponse(String object, List<ModelInfo> data) {

    public static ModelListResponse of(List<ModelInfo> data) {
        return new ModelListResponse("list", data);
    }
}
