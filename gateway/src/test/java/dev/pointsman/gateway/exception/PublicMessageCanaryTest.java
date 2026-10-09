package dev.pointsman.gateway.exception;

import dev.pointsman.gateway.api.PublicError;
import dev.pointsman.gateway.exception.strategy.AnthropicExceptionStrategy;
import dev.pointsman.gateway.exception.strategy.OllamaExceptionStrategy;
import dev.pointsman.gateway.exception.strategy.OpenAiExceptionStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Batch 55, review 54 F2, class-wide: every exception ANY provider strategy produces, from every upstream status and
 * every failure shape the adapters see, renders a client envelope with no provider text. Canaries at the start and
 * the end of the body, nested two causes deep, plus the internal address a WebClient failure names. The typed fields
 * survive, so the fix is not silence.
 */
class PublicMessageCanaryTest {

    private static final String HEAD = "CANARY-HEAD-7f3c";
    private static final String TAIL = "CANARY-TAIL-91ab";
    private static final String ADDRESS = "http://10.9.8.7:8443/v1/chat/completions";

    private final ProviderExceptionMapper mapper = new ProviderExceptionMapper(List.of(
            new OpenAiExceptionStrategy(), new AnthropicExceptionStrategy(), new OllamaExceptionStrategy()));

    @Test
    void noStrategyStatusOrShapeLetsProviderTextIntoTheClientEnvelope() {
        List<String> checked = new ArrayList<>();
        for (String provider : List.of("openai", "anthropic", "ollama", "some-vendor")) {
            for (int status : new int[] {400, 401, 402, 403, 404, 408, 409, 413, 422, 429, 500, 502, 503, 504, 529}) {
                for (Throwable raw : shapes(status)) {
                    GatewayException ex = mapper.map(provider, "m", raw);
                    String rendered = PublicError.envelope(ex).toString();
                    assertThat(rendered).as(provider + " " + status + " " + raw.getClass().getSimpleName() + " -> "
                            + ex.getClass().getSimpleName()).doesNotContain(HEAD).doesNotContain(TAIL)
                            .doesNotContain("10.9.8.7").doesNotContain("secret prompt");
                    assertThat(rendered).contains("type=" + ex.getErrorType());
                    checked.add(ex.getClass().getSimpleName());
                }
            }
        }
        // the classes that USED to append the body are among those exercised
        assertThat(checked).contains("BadGatewayException", "ProviderUnavailableException", "InvalidRequestException",
                "ContextWindowExceededException", "ContentPolicyException", "RateLimitException", "UpstreamAuthException");
    }

    @Test
    void theUpstreamStatusSurvivesAsDigits() {
        GatewayException ex = mapper.map("openai", "m", new TransientAiException("HTTP 503 - " + HEAD + " " + TAIL));
        assertThat(PublicError.envelope(ex).toString()).contains("upstream_status=503");
    }

    @Test
    void aGatewayAuthoredMessageIsKeptVerbatim() {
        GatewayException ex = AllModelsUnavailableException.exhausted(List.of("a", "b"), 3, null);
        assertThat(ex.publicMessage()).isEqualTo(ex.getMessage());
    }

    private static List<Throwable> shapes(int status) {
        String body = HEAD + " upstream said: the user wrote 'my secret prompt' key=sk-live-abc " + TAIL;
        String json = "{\"error\":{\"message\":\"" + body + "\",\"type\":\"x\",\"param\":\"" + TAIL + "\"}}";
        IOException root = new IOException(HEAD + " socket " + TAIL);
        return List.of(
                new NonTransientAiException(status + " - context_length_exceeded " + body),
                new NonTransientAiException(status + " - content_policy " + body),
                new TransientAiException("HTTP " + status + " - " + body, root),
                new NonTransientAiException(status + " - " + json),
                new RuntimeException("Response exception, Status: [" + status + "], Body:[" + body + "]"),
                WebClientResponseException.create(status, "x", new HttpHeaders(), json.getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8, null),
                new WebClientResponseException(status + " Bad from POST " + ADDRESS + " " + HEAD,
                        HttpStatusCode.valueOf(status), "x", new HttpHeaders(), body.getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8, null),
                new IllegalStateException("wrapped " + HEAD + " " + ADDRESS,
                        new TransientAiException("HTTP " + status + " - " + body, root)));
    }

    @SuppressWarnings("unused")
    private static URI unused() { return URI.create(ADDRESS); }
}
