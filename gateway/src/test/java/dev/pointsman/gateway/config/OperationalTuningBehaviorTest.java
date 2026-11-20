package dev.pointsman.gateway.config;

import dev.pointsman.gateway.routing.SessionAffinity;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.observability.PrometheusClient;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import java.time.Clock;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OperationalTuningBehaviorTest {
    @Test void affinityCapacityAndExpiryChangeItsActualPins() {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L);
        var affinity = new SessionAffinity(clock, 1, 10);
        affinity.pin("first", "p1");
        affinity.pin("second", "p2");
        assertThat(affinity.pinnedProvider("first")).isEqualTo("p1");
        assertThat(affinity.pinnedProvider("second")).isNull();
        when(clock.millis()).thenReturn(11L);
        affinity.pin("second", "p2");
        assertThat(affinity.pinnedProvider("first")).isNull();
        assertThat(affinity.pinnedProvider("second")).isEqualTo("p2");
    }

    @Test void parameterTimeoutActuallyCancelsASlowFetch() {
        var builder = WebClient.builder().exchangeFunction(request -> Mono.delay(Duration.ofMillis(100))
                .map(ignored -> ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"version\":1,\"keys\":{}}").build()));
        var endpoint = new PolicyServiceEndpoint("http://localhost:9");
        try (var fast = new PolicyClient(builder, endpoint, 50, 50, 10, 5, 4, 5, 3);
             var slow = new PolicyClient(builder, endpoint, 50, 50, 10, 5000, 4, 5, 3)) {
            assertThat(fast.fetchParameters()).isEmpty();
            assertThat(slow.fetchParameters()).isPresent();
        }
    }

    @Test void prometheusReadTimeoutIsAppliedToTheHttpRequest() {
        var server = new com.github.tomakehurst.wiremock.WireMockServer(
                com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort());
        server.start();
        try {
            server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                    com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo("/api/v1/query"))
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse()
                            .withFixedDelay(200).withHeader("Content-Type", "application/json")
                            .withBody("{\"status\":\"success\",\"data\":{\"result\":[]}}")));
            assertThatThrownBy(() -> new PrometheusClient(server.baseUrl(), 2000, 5).queryScalar("up"))
                    .isInstanceOf(PrometheusClient.PrometheusUnavailableException.class);
            assertThat(new PrometheusClient(server.baseUrl(), 2000, 5000).queryScalar("up")).isNull();
        } finally { server.stop(); }
    }

    @Test void invalidOperationalSettingsRefuseConstruction() {
        assertThatThrownBy(() -> new SessionAffinity(Clock.systemUTC(), 0, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionAffinity(Clock.systemUTC(), 1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenEstimator(4096, "estimate", null, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PrometheusClient("http://localhost:9", 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicyClient(WebClient.builder(), new PolicyServiceEndpoint("http://localhost:9"),
                50, 50, 10, 2000, 0, 5, 3)).isInstanceOf(IllegalArgumentException.class);
    }
}
