package dev.pointsman.gateway.proxy;

import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Keeps a provider's 429 intact - status, HEADERS and body - on its way into the exception
 * strategy, on both the sync and the streaming client.
 *
 * <h2>Why this exists</h2>
 * Spring AI's clients install their own status handler, which turns any error response into a
 * {@code NonTransientAiException} whose message is {@code "429 - <body>"} and whose headers are
 * gone. The strategy then maps the status "from message" and the one thing a 429 carries that
 * is worth reading - how long the provider asked us to wait - never arrives. The strategy's own
 * first choice has always been an {@code HttpStatusCodeException} in the cause chain ("most
 * reliable"), so this capture produces exactly that, one step BEFORE the status handler runs:
 * an interceptor on the {@code RestClient} and a filter on the {@code WebClient}, each of which
 * sees the raw response and, on a 429 only, throws {@link HttpClientErrorException} built with
 * the real headers and body. Everything else passes through untouched.
 *
 * <h2>429 only, deliberately</h2>
 * Narrowing to one status keeps the failure surface of every other response byte-identical: a
 * 401 still maps exactly as it did, a 5xx still feeds the breaker through the same message
 * path, and the two other users of the shared builders (the policy client, the guardrail
 * transports) see a different exception type only for a status they do not receive.
 * Anthropic's 529 overloaded also carries a wait, and is NOT captured here: it is a health
 * condition by the taxonomy, and widening the capture is a separate ruling.
 */
public final class UpstreamRateLimitCapture {

    private UpstreamRateLimitCapture() {
    }

    /** The sync half: a {@code RestClient} interceptor. */
    public static ClientHttpRequestInterceptor restInterceptor() {
        return (request, body, execution) -> {
            ClientHttpResponse response = execution.execute(request, body);
            if (response.getStatusCode().value() != HttpStatus.TOO_MANY_REQUESTS.value()) {
                return response;
            }
            byte[] bytes = readQuietly(response);
            throw HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS,
                    "Too Many Requests", response.getHeaders(), bytes, StandardCharsets.UTF_8);
        };
    }

    /** The streaming half: a {@code WebClient} filter with the same contract. */
    public static ExchangeFilterFunction webFilter() {
        return (request, next) -> next.exchange(request).flatMap(response -> {
            if (response.statusCode().value() != HttpStatus.TOO_MANY_REQUESTS.value()) {
                return Mono.just(response);
            }
            return response.bodyToMono(String.class).defaultIfEmpty("")
                    .flatMap(body -> Mono.error(HttpClientErrorException.create(
                            HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests",
                            response.headers().asHttpHeaders(),
                            body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)));
        });
    }

    private static byte[] readQuietly(ClientHttpResponse response) {
        try {
            return response.getBody().readAllBytes();
        } catch (IOException unreadable) {
            return new byte[0];   // the status and headers are the point; a lost body is a detail
        }
    }
}
