package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Deserialization of OpenAI message content — both the plain-string and the multimodal-array forms. */
class ChatMessageTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void deserializesPlainStringContent() throws Exception {
        ChatMessage m = mapper.readValue("{\"role\":\"user\",\"content\":\"Hello\"}", ChatMessage.class);
        assertThat(m.role()).isEqualTo("user");
        assertThat(m.content()).isEqualTo("Hello");
        assertThat(m.contentParts()).isEmpty();
        assertThat(m.hasImage()).isFalse();
    }

    @Test
    void deserializesMultimodalTextPlusImage() throws Exception {
        String json = """
            { "role": "user", "content": [
                { "type": "text", "text": "What's in this photo?" },
                { "type": "image_url", "image_url": { "url": "data:image/png;base64,AAAA" } }
            ]}""";

        ChatMessage m = mapper.readValue(json, ChatMessage.class);

        assertThat(m.content()).isEqualTo("What's in this photo?");   // text flattened for the text path
        assertThat(m.hasImage()).isTrue();                            // the routing signal
        assertThat(m.contentParts()).hasSize(2);
        assertThat(m.contentParts().get(1).isImage()).isTrue();
        assertThat(m.contentParts().get(1).imageUrl().url()).isEqualTo("data:image/png;base64,AAAA");
    }

    @Test
    void wholeRequestWithAnImageDeserializes() throws Exception {
        String json = """
            { "model": "economy", "messages": [
                { "role": "user", "content": [
                    { "type": "text", "text": "describe" },
                    { "type": "image_url", "image_url": { "url": "http://img" } }
                ]}
            ]}""";

        ChatCompletionRequest req = mapper.readValue(json, ChatCompletionRequest.class);

        assertThat(req.model()).isEqualTo("economy");
        assertThat(req.messages()).hasSize(1);
        assertThat(req.messages().get(0).hasImage()).isTrue();
    }

    @Test
    void serializationStaysTextOnlyAndBackwardCompatible() throws Exception {
        // The 2-arg form and content() returning text keep every existing consumer working.
        String out = mapper.writeValueAsString(new ChatMessage("assistant", "hi there"));
        assertThat(out).contains("\"content\":\"hi there\"").doesNotContain("contentParts");
    }
}
