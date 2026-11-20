package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * One part of a multimodal message's content, in the OpenAI wire format: either a text fragment
 * ({@code {"type":"text","text":"…"}}) or an image reference
 * ({@code {"type":"image_url","image_url":{"url":"…"}}}).
 *
 * <p>v0.1 uses these only to make routing <em>capability-aware</em> — the constraint filter routes an
 * image request to a vision-capable model. Actual image proxying to providers is a later step; until
 * then the model side is a stub and only the text is forwarded.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContentPart(String type, String text, @JsonProperty("image_url") ImageUrl imageUrl) {

    /** An image reference; {@code detail} is OpenAI's optional {@code low|high|auto} hint. */
    public record ImageUrl(String url, String detail) {
    }

    public static ContentPart text(String text) {
        return new ContentPart("text", text, null);
    }

    public static ContentPart image(String url) {
        return new ContentPart("image_url", null, new ImageUrl(url, null));
    }

    /** A non-text, non-image part (audio/file/unknown): only the TYPE is retained — enough for
     *  requires(r) extraction (REQ-S3-01); payload proxying for these modalities is v0.2. */
    public static ContentPart other(String type) {
        return new ContentPart(type, null, null);
    }

    public boolean isText() {
        return "text".equals(type);
    }

    public boolean isImage() {
        return "image_url".equals(type);
    }
}
