package io.illg.gateway.routing;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.ContentPart;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ModelCapabilityException;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.tenancy.PricingProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link ConstraintFilter} — keep only candidates that can satisfy the input modality. */
class ConstraintFilterTest {

    private final ConstraintFilter filter = new ConstraintFilter(new ModelCatalog(
            new RoutingProperties(List.of(), "openai", Map.of()),
            new PricingProperties(Map.of()),
            new ModelAliasProperties(Map.of()),
            new CatalogProperties(Map.of(
                    "gpt-4o-mini", meta(List.of("text", "image")),     // vision-capable
                    "llama3.3", meta(List.of("text"))))));             // text-only; claude is uncatalogued

    private static CatalogProperties.ModelMetadata meta(List<String> modality) {
        return new CatalogProperties.ModelMetadata(null, null, "economy", null, modality, 128000, List.of(), List.of());
    }

    private static final RouteCandidate GPT = RouteCandidate.of("openai", "gpt-4o-mini");      // vision
    private static final RouteCandidate LLAMA = RouteCandidate.of("ollama", "llama3.3");       // text-only
    private static final RouteCandidate CLAUDE = RouteCandidate.of("anthropic", "claude-haiku-4-5"); // uncatalogued

    private static ChatCompletionRequest textRequest() {
        return new ChatCompletionRequest("g", List.of(new ChatMessage("user", "hi")), null, null, false);
    }

    private static ChatCompletionRequest imageRequest() {
        ChatMessage m = new ChatMessage("user", "describe",
                List.of(ContentPart.text("describe"), ContentPart.image("http://img")));
        return new ChatCompletionRequest("g", List.of(m), null, null, false);
    }

    @Test
    void textRequestKeepsEveryCandidate() {
        assertThat(filter.apply(List.of(GPT, LLAMA, CLAUDE), new RouteContext(textRequest(), "g")))
                .containsExactly(GPT, LLAMA, CLAUDE);
    }

    @Test
    void imageRequestDropsTextOnlyButKeepsVisionAndUnknown() {
        // llama3.3 is explicitly text-only → dropped; claude is uncatalogued → unknown → kept (never guess).
        assertThat(filter.apply(List.of(GPT, LLAMA, CLAUDE), new RouteContext(imageRequest(), "g")))
                .containsExactly(GPT, CLAUDE);
    }

    @Test
    void imageRequestWithNoCapableCandidateThrows422() {
        assertThatThrownBy(() -> filter.apply(List.of(LLAMA), new RouteContext(imageRequest(), "vision-group")))
                .isInstanceOf(ModelCapabilityException.class)
                .hasMessageContaining("image")
                .hasMessageContaining("vision-group");
    }
}
