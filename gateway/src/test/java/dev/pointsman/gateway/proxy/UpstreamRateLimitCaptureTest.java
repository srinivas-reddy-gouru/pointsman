package dev.pointsman.gateway.proxy;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A 429 reaches the strategy with its headers on both clients; every other status is untouched.
 * Without this capture the strategy maps the status "from message" and the provider's
 * Retry-After never arrives - observed in the credential-pools run.
 */
class UpstreamRateLimitCaptureTest {

    private static ClientHttpResponse response(HttpStatus status, HttpHeaders headers, String body) {
        return new ClientHttpResponse() {
            @Override public HttpStatusCode getStatusCode() { return status; }
            @Override public String getStatusText() { return status.getReasonPhrase(); }
            @Override public void close() { }
            @Override public InputStream getBody() {
                return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            }
            @Override public HttpHeaders getHeaders() { return headers; }
        };
    }

    private static HttpHeaders retryAfter(String seconds) {
        HttpHeaders h = new HttpHeaders();
        h.add("Retry-After", seconds);
        return h;
    }

    @Test
    void theSyncInterceptorTurnsA429IntoAnExceptionThatKeepsItsHeaders() {
        ClientHttpRequestExecution execution = (req, body) ->
                response(HttpStatus.TOO_MANY_REQUESTS, retryAfter("20"),
                        "{\"error\":{\"message\":\"Rate limit reached\"}}");
        assertThatThrownBy(() -> UpstreamRateLimitCapture.restInterceptor().intercept(
                new MockClientHttpRequest(HttpMethod.POST, URI.create("http://x/v1/chat/completions")),
                new byte[0], execution))
                .isInstanceOfSatisfying(HttpClientErrorException.class, ex -> {
                    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(ex.getResponseHeaders()).isNotNull();
                    assertThat(ex.getResponseHeaders().getFirst("Retry-After")).isEqualTo("20");
                    assertThat(ex.getResponseBodyAsString()).contains("Rate limit reached");
                });
    }

    @Test
    void theSyncInterceptorLeavesEveryOtherStatusAlone() throws Exception {
        ClientHttpResponse ok = response(HttpStatus.OK, new HttpHeaders(), "{}");
        ClientHttpResponse unauthorized = response(HttpStatus.UNAUTHORIZED, new HttpHeaders(), "nope");
        MockClientHttpRequest request =
                new MockClientHttpRequest(HttpMethod.POST, URI.create("http://x/v1/chat/completions"));
        assertThat(UpstreamRateLimitCapture.restInterceptor()
                .intercept(request, new byte[0], (r, b) -> ok)).isSameAs(ok);
        assertThat(UpstreamRateLimitCapture.restInterceptor()
                .intercept(request, new byte[0], (r, b) -> unauthorized)).isSameAs(unauthorized);
    }

    @Test
    void theStreamingFilterDoesTheSame() {
        ClientRequest request = ClientRequest.create(HttpMethod.POST,
                URI.create("http://x/v1/chat/completions")).build();
        ClientResponse limited = ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "7").body("{\"error\":\"slow down\"}").build();
        StepVerifier.create(UpstreamRateLimitCapture.webFilter()
                        .filter(request, r -> Mono.just(limited)))
                .expectErrorSatisfies(err -> {
                    assertThat(err).isInstanceOf(HttpClientErrorException.class);
                    HttpClientErrorException ex = (HttpClientErrorException) err;
                    assertThat(ex.getResponseHeaders().getFirst("Retry-After")).isEqualTo("7");
                    assertThat(ex.getResponseBodyAsString()).contains("slow down");
                })
                .verify();

        ClientResponse ok = ClientResponse.create(HttpStatus.OK).body("data: {}").build();
        StepVerifier.create(UpstreamRateLimitCapture.webFilter().filter(request, r -> Mono.just(ok)))
                .expectNextMatches(r -> r.statusCode().value() == 200)
                .verifyComplete();
    }
}
