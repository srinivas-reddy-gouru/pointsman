package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;

/**
 * One model entry in the {@code GET /v1/models} response.
 *
 * <p>Core fields ({@code id}, {@code object}, {@code created}, {@code owned_by}) follow the OpenAI
 * wire format so any OpenAI-compatible client can parse them without modification.
 * Gateway-specific extensions ({@code family}, {@code tier}, {@code cost_per_1k}, …) are included
 * only when the operator has configured values for them; absent fields are omitted from the JSON via
 * {@link JsonInclude.Include#NON_NULL}.
 *
 * <h2>Object types</h2>
 * <ul>
 *   <li>{@code "model"} — a concrete model ID that callers can send directly (e.g. {@code gpt-4o-mini}).</li>
 *   <li>{@code "model-group"} — a logical group name that the gateway routes across multiple
 *       provider/model candidates (e.g. {@code chat-smart}).</li>
 * </ul>
 *
 * <h2>Alias fields</h2>
 * <ul>
 *   <li>{@code aliases} — deprecated/legacy model IDs that resolve to this model.</li>
 *   <li>{@code deprecated = true} + {@code alias_for} — this entry IS a deprecated alias; send the
 *       {@code alias_for} value instead.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelInfo(
        String id,
        String object,
        long created,

        @JsonProperty("owned_by")
        String ownedBy,

        // ── Catalog metadata (present only when operator has configured values) ─
        String family,
        String tier,

        @JsonProperty("cost_per_1k")
        BigDecimal costPer1k,

        List<String> modality,
        Integer context,
        List<String> params,
        /** The closed-schema feature claims the registry PARSED for this row (lowercase, sorted),
         *  e.g. {@code ["embeddings"]} for a vector model or {@code ["json_mode","tools"]}; omitted
         *  when the row claims none. Additive beside the legacy {@code params} list, which echoes
         *  the raw yaml catalog key and cannot say what a row-authored model claims. */
        List<String> features,
        List<String> tags,

        // ── Alias info ────────────────────────────────────────────────────────
        List<String> aliases,   // deprecated IDs that resolve to this model
        Boolean deprecated,     // true when this entry itself is a deprecated alias
        @JsonProperty("alias_for") String aliasFor   // canonical ID this deprecated entry resolves to
) {
}
