package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.InvalidRequestException;
import dev.pointsman.gateway.exception.ModelNotFoundException;
import dev.pointsman.gateway.exception.ProviderTimeoutException;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.exception.UpstreamAuthException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The GOOGLE error dialect: the {@code status} STRING is authoritative (Google reuses HTTP codes
 * across meanings), unknown grammar falls through to the generic pipeline, and — the discipline
 * property — this strategy is NEVER selectable by provider name.
 */
class GoogleErrorGrammarStrategyTest {

    private final GoogleErrorGrammarStrategy strategy = new GoogleErrorGrammarStrategy();

    private static final String PROVIDER = "some-row-provider";
    private static final String MODEL = "gemini-2.0-flash";

    // ── never name-selected: quirk-only routing ───────────────────────────────

    @Test
    void supportsNothingByName() {
        // The errorGrammar QUIRK selects this strategy; the name-keyed mapper never may. A grammar
        // is a dialect, not a vendor — no name, not even "gemini", routes here.
        assertThat(strategy.supports("gemini")).isFalse();
        assertThat(strategy.supports("google")).isFalse();
        assertThat(strategy.supports("openai")).isFalse();
        assertThat(strategy.supports(null)).isFalse();
    }

    // ── the dialect: status string → typed exception ──────────────────────────

    @Test
    void resourceExhaustedIsARateLimitRegardlessOfConfusingHttpCode() {
        // Google's OpenAI-compat layer has been observed sending quota errors with 429; the string
        // is what we trust — prove it maps even when the HTTP code alone would say otherwise (403).
        var ex = googleError(HttpStatus.FORBIDDEN, "RESOURCE_EXHAUSTED", "Quota exceeded");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void authStatusesMapToUpstreamAuthTheOperatorsProblem() {
        assertThat(strategy.map(PROVIDER, MODEL,
                googleError(HttpStatus.BAD_REQUEST, "UNAUTHENTICATED", "API key expired")))
                .isInstanceOf(UpstreamAuthException.class);   // 400 on the wire; auth in truth
        assertThat(strategy.map(PROVIDER, MODEL,
                googleError(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "no access")))
                .isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void theRemainingStatusStringsMapToTheirTypedExceptions() {
        assertThat(strategy.map(PROVIDER, MODEL, googleError(HttpStatus.BAD_REQUEST,
                "INVALID_ARGUMENT", "bad temperature"))).isInstanceOf(InvalidRequestException.class);
        assertThat(strategy.map(PROVIDER, MODEL, googleError(HttpStatus.NOT_FOUND,
                "NOT_FOUND", "no such model"))).isInstanceOf(ModelNotFoundException.class);
        assertThat(strategy.map(PROVIDER, MODEL, googleError(HttpStatus.GATEWAY_TIMEOUT,
                "DEADLINE_EXCEEDED", "too slow"))).isInstanceOf(ProviderTimeoutException.class);
        assertThat(strategy.map(PROVIDER, MODEL, googleError(HttpStatus.SERVICE_UNAVAILABLE,
                "UNAVAILABLE", "overloaded"))).isInstanceOf(ProviderUnavailableException.class);
        assertThat(strategy.map(PROVIDER, MODEL, googleError(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL", "oops"))).isInstanceOf(ProviderUnavailableException.class);
    }

    // ── fall-through: non-google grammar uses the generic pipeline ────────────

    @Test
    void openAiShapedBodiesFallThroughToTheGenericPipeline() {
        // No "status" string → not the google grammar → the generic HTTP-status mapping still
        // produces the right type (a plain 429 stays a rate limit).
        var openAiShaped = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "429",
                new HttpHeaders(),
                "{\"error\":{\"message\":\"rate limited\",\"type\":\"tokens\"}}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);
        assertThat(strategy.map(PROVIDER, MODEL, openAiShaped)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void anUnrecognisedStatusStringFallsThroughInsteadOfGuessing() {
        var ex = googleError(HttpStatus.TOO_MANY_REQUESTS, "SOME_FUTURE_STATUS", "novel");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);   // via 429
    }

    private static HttpClientErrorException googleError(HttpStatus http, String status, String message) {
        String body = "{\"error\":{\"code\":" + http.value() + ",\"message\":\"" + message
                + "\",\"status\":\"" + status + "\"}}";
        return HttpClientErrorException.create(http, String.valueOf(http.value()),
                new HttpHeaders(), body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }
}
