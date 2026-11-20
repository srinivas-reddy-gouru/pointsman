package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.ModelCapabilityException;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link ConstraintFilter} — keep only candidates that can satisfy the input modality. */
class ConstraintFilterTest {

    private final ConstraintFilter filter = new ConstraintFilter(TestRegistries.catalog(
            new RoutingProperties(List.of(), "openai", Map.of()),
            new PricingProperties(Map.of()),
            new ModelAliasProperties(Map.of()),
            new CatalogProperties(Map.of(
                    "gpt-4o-mini", meta(List.of("text", "image")),     // vision-capable
                    "llama3.3", meta(List.of("text"))))));             // text-only; claude is uncatalogued

    private static CatalogProperties.ModelMetadata meta(List<String> modality) {
        return meta(modality, 128000);
    }

    private static CatalogProperties.ModelMetadata meta(List<String> modality, Integer context) {
        return new CatalogProperties.ModelMetadata(null, null, "economy", null, modality, context, List.of(), List.of());
    }

    /** A request whose total message text is exactly {@code chars} characters long. */
    private static ChatCompletionRequest requestWithChars(int chars) {
        return new ChatCompletionRequest("g",
                List.of(new ChatMessage("user", "a".repeat(chars))), null, null, false);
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

    // ── Context window gate ───────────────────────────────────────────────────

    @Test
    void contextWindowKeepsAllWhenRequestFits() {
        // 400 chars → 100 estimated tokens; model context = 1000 → fits
        ConstraintFilter f = filterWith("small-model", meta(List.of("text"), 1000));
        RouteCandidate c = RouteCandidate.of("openai", "small-model");
        assertThat(f.apply(List.of(c), new RouteContext(requestWithChars(400), "g")))
                .containsExactly(c);
    }

    @Test
    void contextWindowDropsModelThatIsTooSmall() {
        // 4400 chars → 1100 estimated tokens; tiny-model context=1000 → dropped; big-model context=128000 → kept
        ConstraintFilter f = filterWith(
                "tiny-model", meta(List.of("text"), 1000),
                "big-model",  meta(List.of("text"), 128000));
        RouteCandidate tiny = RouteCandidate.of("openai", "tiny-model");
        RouteCandidate big  = RouteCandidate.of("openai", "big-model");

        assertThat(f.apply(List.of(tiny, big), new RouteContext(requestWithChars(4400), "g")))
                .containsExactly(big);
    }

    @Test
    void contextWindowKeepsUncataloguedModel() {
        // Model not in catalog at all — unknown beats wrong; must be kept even for large requests
        ConstraintFilter f = filterWith("known-model", meta(List.of("text"), 100));
        RouteCandidate unknown = RouteCandidate.of("ollama", "uncatalogued-model");

        assertThat(f.apply(List.of(unknown), new RouteContext(requestWithChars(4400), "g")))
                .containsExactly(unknown);
    }

    @Test
    void contextWindowKeepsModelWithNullContext() {
        // Model in catalog but context field is null (unspecified) → keep regardless of request size
        ConstraintFilter f = filterWith("no-ctx-model", meta(List.of("text"), null));
        RouteCandidate c = RouteCandidate.of("openai", "no-ctx-model");

        assertThat(f.apply(List.of(c), new RouteContext(requestWithChars(40_000), "g")))
                .containsExactly(c);
    }

    @Test
    void contextWindowThrowsWhenAllCandidatesExceedLimit() {
        // 4400 chars → 1100 estimated tokens; both models are smaller than that
        ConstraintFilter f = filterWith(
                "model-a", meta(List.of("text"), 500),
                "model-b", meta(List.of("text"), 1000));
        RouteCandidate a = RouteCandidate.of("openai", "model-a");
        RouteCandidate b = RouteCandidate.of("openai", "model-b");

        assertThatThrownBy(() -> f.apply(List.of(a, b), new RouteContext(requestWithChars(4400), "chat-group")))
                .isInstanceOf(ContextWindowExceededException.class)
                .hasMessageContaining("chat-group")
                .hasMessageContaining("1100")    // estimated tokens
                .hasMessageContaining("1000");   // largest available window
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static ConstraintFilter filterWith(String model, CatalogProperties.ModelMetadata m) {
        return new ConstraintFilter(catalog(Map.of(model, m)));
    }

    private static ConstraintFilter filterWith(String m1, CatalogProperties.ModelMetadata meta1,
                                               String m2, CatalogProperties.ModelMetadata meta2) {
        return new ConstraintFilter(catalog(Map.of(m1, meta1, m2, meta2)));
    }

    private static ModelCatalog catalog(Map<String, CatalogProperties.ModelMetadata> models) {
        return TestRegistries.catalog(
                new RoutingProperties(List.of(), "openai", Map.of()),
                new PricingProperties(Map.of()),
                new ModelAliasProperties(Map.of()),
                new CatalogProperties(models));
    }
}
