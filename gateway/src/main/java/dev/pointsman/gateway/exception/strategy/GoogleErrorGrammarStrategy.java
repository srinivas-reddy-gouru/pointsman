package dev.pointsman.gateway.exception.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.InvalidRequestException;
import dev.pointsman.gateway.exception.ModelNotFoundException;
import dev.pointsman.gateway.exception.ProviderTimeoutException;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.exception.UpstreamAuthException;

/**
 * The GOOGLE error dialect ({@code errorGrammar: google} quirk) — Gemini's OpenAI-compat endpoint
 * keeps Google's error grammar: {@code {"error":{"code":429,"status":"RESOURCE_EXHAUSTED",…}}}.
 * The {@code status} STRING is the authoritative signal (Google reuses HTTP codes across meanings
 * — e.g. 400 for both malformed requests and expired credentials — so the string, not the code,
 * disambiguates). Unknown or absent status falls through to the generic pipeline.
 *
 * <p><b>Selected by QUIRK, never by name:</b> {@link #supports} is always false, so the name-keyed
 * {@link dev.pointsman.gateway.exception.ProviderExceptionMapper} can never pick this strategy — only a
 * providers row saying {@code errorGrammar: google} routes errors here. A grammar is a dialect
 * shared by whoever speaks it; it is not a vendor branch. (Deliberately not a Spring component,
 * like {@link GenericExceptionStrategy}.)
 */
public final class GoogleErrorGrammarStrategy extends AbstractProviderExceptionStrategy {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Never name-selected — the adapter picks this strategy from the errorGrammar quirk only. */
    @Override
    public boolean supports(String provider) {
        return false;
    }

    @Override
    protected GatewayException mapProviderSpecific(
            String provider, String model, Throwable raw, String responseBody) {
        String status = googleStatusOf(responseBody);
        if (status == null) {
            return null;                                   // not the google grammar — generic pipeline
        }
        return switch (status) {
            case "RESOURCE_EXHAUSTED" -> new RateLimitException(provider, model, raw);
            case "UNAUTHENTICATED", "PERMISSION_DENIED" -> new UpstreamAuthException(provider, model, raw);
            case "INVALID_ARGUMENT", "FAILED_PRECONDITION", "OUT_OF_RANGE" ->
                    new InvalidRequestException(provider, model, raw);
            case "NOT_FOUND" -> new ModelNotFoundException(provider, model, raw);
            case "DEADLINE_EXCEEDED" -> new ProviderTimeoutException(provider, model, raw);
            case "UNAVAILABLE", "INTERNAL", "ABORTED", "UNKNOWN" ->
                    new ProviderUnavailableException(provider, model, raw);
            default -> null;                               // unrecognised status → generic pipeline
        };
    }

    /** {@code error.status} (or top-level {@code status}) from a Google-grammar body, else null. */
    private static String googleStatusOf(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(responseBody);
            String nested = root.path("error").path("status").asText(null);
            return nested != null ? nested : root.path("status").asText(null);
        } catch (Exception notJson) {
            return null;
        }
    }
}
