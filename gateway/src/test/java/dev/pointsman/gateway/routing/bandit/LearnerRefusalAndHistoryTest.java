package dev.pointsman.gateway.routing.bandit;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.config.PolicyServiceEndpoint;
import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.routing.RoutingOutcome;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The gateway's side of the learning-history lifecycle (accountable-learning contract, sections 9-10).
 *
 * <p>A learner REFUSAL is an answer, not an outage: an event outside the history window, a history full inside it, a
 * conflict or a composition mismatch cannot succeed on retry, so it is never retried, never counts toward opening the
 * breaker, and is dropped under its own closed-vocabulary reason - while an unreachable learner still retries and trips
 * the breaker as before. And what the learner publishes about its history (and the ts2 coverage per arm) must reach
 * the gateway's snapshot intact.
 */
class LearnerRefusalAndHistoryTest {

    @RegisterExtension
    static WireMockExtension learner = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private final java.util.List<PolicyClient> clients = new java.util.ArrayList<>();
    @org.junit.jupiter.api.AfterEach void closeClients() { clients.forEach(PolicyClient::close); }

    PolicyClient client() {
        String url = learner.baseUrl();
        var c = new PolicyClient(WebClient.builder(), new PolicyServiceEndpoint(url, url), 500, 50, 10, 2000, 4, 5, 3);
        clients.add(c);
        return c;
    }

    static PolicyRewardRequest request(String id) {
        return new PolicyRewardRequest(id, 1.0, 10L, 0.001, null, "t", "chat", "v:m", "posterior", 1.0, null, "",
                PolicyRewardRequest.SIGNAL_COMPLETION, 0L, (PolicyRewardRequest.DecisionContextDto) null);
    }

    @Test
    void eachDefinitiveRefusalIsTypedAndNeverTripsTheBreaker() {
        PolicyClient c = client();
        int[] statuses = {410, 507, 409, 422, 422};
        String[] bodies = {"{\"detail\":\"outside_history_window: decision at 1 is older\"}",
                "{\"detail\":\"history_full_within_window: 9 ts2 events\"}", "{\"detail\":\"conflict\"}",
                "{\"detail\":\"composition_mismatch: gateway composed 0.2\"}", "{\"detail\":\"something else\"}"};
        String[] reasons = {"outside_history_window", "history_full_within_window", "conflict", "composition_mismatch",
                "invalid"};
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < statuses.length; i++) {
                learner.stubFor(post(urlPathEqualTo("/policy/reward"))
                        .willReturn(aResponse().withStatus(statuses[i]).withBody(bodies[i])));
                String expected = reasons[i];
                assertThatThrownBy(() -> c.rewardOrThrow(request("r")))
                        .isInstanceOfSatisfying(PolicyClient.RewardRefused.class,
                                e -> assertThat(e.reason()).isEqualTo(expected));
            }
        }
        assertThat(breakerOf(c).getState()).as("fifteen refusals: the learner was up and answering")
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void anUnreachableLearnerStillTripsTheBreaker() {
        PolicyClient c = client();
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(503)));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> c.rewardOrThrow(request("r")))
                    .isNotInstanceOf(PolicyClient.RewardRefused.class);
        }
        assertThat(breakerOf(c).getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void aRefusedRewardIsSentOnceAndDroppedUnderItsReason() {
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(410)
                .withBody("{\"detail\":\"outside_history_window: gone\"}")));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null);
        RewardReporter reporter = new RewardReporter(client(), new RewardComputer(props), mock(ModelRegistry.class),
                null, props, Optional.empty(), GatewayTracing.disabled(), meters, 10, 3, 1, 1000, 15, 1000);
        try {
            reporter.reportFailure(new RoutingOutcome("late", System.currentTimeMillis(), "v:m", "bandit",
                    SamplingKey.compose("t", "chat", null), "posterior", null));
            reporter.awaitIdle(Duration.ofSeconds(5));
        } finally {
            reporter.stop();
        }
        learner.verify(1, postRequestedFor(urlPathEqualTo("/policy/reward")));   // three attempts configured, one sent
        assertThat(meters.counter("gateway.bandit.rewards.dropped", "reason", "refused_outside_history_window",
                "provenance", "posterior").count()).isEqualTo(1.0);
        assertThat(meters.find("gateway.bandit.rewards.dropped").tag("reason", "retries_exhausted").counter()).isNull();
    }

    @Test
    void theLearnersHistoryAndTs2CoverageReachTheSnapshot() {
        learner.stubFor(get(urlPathEqualTo("/policy/parameters")).willReturn(okJson("""
                {"version": 3, "sampler": "thompson", "change_points": 0, "lints_keys": {},
                 "keys": {"t:chat|ls=ts2": {"learning_semantics": "ts2", "arms": {
                     "v:m": {"alpha": 3.5, "beta": 1.5, "original_seed_strength": 0.0, "observed": 4, "rated": 1,
                             "effective_mass": 3.0}}},
                          "t:chat": {"arms": {"v:m": {"alpha": 9.0, "beta": 2.0, "original_seed_strength": 0.0}}}},
                 "history": {"window_ms": 600000, "skew_ms": 300000, "envelope_ttl_ms": 300000,
                             "watermark_ms": 17, "ts2_events": 8, "ts2_limit": 10, "utilization": 0.8}}""")));
        PolicyClient c = client();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        BanditParametersRegistry registry = new BanditParametersRegistry(c, meters);
        registry.poll();

        BanditParameters p = registry.current();
        assertThat(p.coverageFor("t:chat|ls=ts2", "v:m")).isEqualTo(new BanditParameters.Coverage(4, 1));
        assertThat(p.coverageFor("t:chat", "v:m")).as("a ts1 key has no coverage").isNull();
        assertThat(c.lastHistory()).hasValueSatisfying(h -> {
            assertThat(h.windowMs()).isEqualTo(600_000L);
            assertThat(h.ts2Events()).isEqualTo(8L);
        });
        assertThat(meters.get("gateway.bandit.learner.history.utilization").gauge().value()).isEqualTo(0.8);
        // the learner assumes 5-minute envelopes; this gateway honours 15: authentic late ratings would be refused
        assertThat(meters.get("gateway.bandit.learner.history.window_short").gauge().value()).isEqualTo(1.0);
    }

    private static CircuitBreaker breakerOf(PolicyClient c) {
        try {
            var f = PolicyClient.class.getDeclaredField("circuitBreaker");
            f.setAccessible(true);
            return (CircuitBreaker) f.get(c);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
