package dev.pointsman.gateway.routing.bandit;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.config.PolicyServiceEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.reactive.function.client.WebClient;
import java.util.concurrent.ConcurrentLinkedQueue;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.*;

/** Real HTTP cancellation/late replies, without a global Reactor hook or error suppression. This covers the client
 * transport race, not the learner's durable deduplication; that remains a separate integration requirement. */
@Timeout(120)
class PolicyRewardLateResponseTest {
    @RegisterExtension static WireMockExtension learner = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private final java.util.List<PolicyClient> clients = new java.util.ArrayList<>();

    @org.junit.jupiter.api.AfterEach void closeClients() { clients.forEach(PolicyClient::close); }

    private PolicyClient client(long timeout) {
        var c = new PolicyClient(WebClient.builder(), new PolicyServiceEndpoint(learner.baseUrl(), learner.baseUrl()),
                timeout, 100, 10, 2000, 1, 1000, 3);
        clients.add(c);
        return c;
    }

    @Test void timedOutAndBoundaryRepliesDoNotDropErrorsAndTheClientRecovers() throws Exception {
        var events = new ConcurrentLinkedQueue<String>();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("reactor.core.publisher.Operators");
        var appender = new ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) { events.add(event.getFormattedMessage()); }
        };
        appender.start(); logger.addAppender(appender);
        boolean wasAutomatic = reactor.core.publisher.Hooks.isAutomaticContextPropagationEnabled();
        try {
            for (boolean automatic : new boolean[]{false, true}) {
                if (automatic) reactor.core.publisher.Hooks.enableAutomaticContextPropagation();
                else reactor.core.publisher.Hooks.disableAutomaticContextPropagation();
                learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)));
                client(2000).rewardOrThrow(LearnerRefusalAndHistoryTest.request("warm-" + automatic));
                var client = client(200); // the historical reward-call budget
                // Keep this transport test below its 100% breaker threshold even if every delayed call times out.
                // The 1000-call window retains this successful call; breaker transitions have their own tests.
                client.rewardOrThrow(LearnerRefusalAndHistoryTest.request("healthy-" + automatic));
                int timeouts = 0;
                for (int status : new int[]{200, 409, 503}) {
                    int responses = 0;
                    for (int i = 0; i < 40; i++) {
                        // Exercise timely/late controls as well as replies at the historical 200ms boundary.
                        int delay = i < 3 ? 0 : i < 10 ? 800 : 195 + i % 11;
                        learner.stubFor(post(urlPathEqualTo("/policy/reward"))
                                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                                        .withBody("{\"detail\":\"boundary\"}").withFixedDelay(delay)));
                        try {
                            client.rewardOrThrow(LearnerRefusalAndHistoryTest.request("late-" + automatic + "-" + status + "-" + i));
                            assertThat(status).as("a timely HTTP failure must not be swallowed").isEqualTo(200);
                            responses++;
                        } catch (RuntimeException failure) {
                            Throwable root = failure;
                            while (root.getCause() != null) root = root.getCause();
                            if (root instanceof java.util.concurrent.TimeoutException) timeouts++;
                            else if (status == 409) {
                                assertThat(failure).isInstanceOf(PolicyClient.RewardRefused.class);
                                assertThat(((PolicyClient.RewardRefused) failure).status()).isEqualTo(409);
                                responses++;
                            } else if (status == 503) {
                                assertThat(failure).isInstanceOf(org.springframework.web.reactive.function.client.WebClientResponseException.class);
                                assertThat(((org.springframework.web.reactive.function.client.WebClientResponseException) failure)
                                        .getStatusCode().value()).isEqualTo(503);
                                responses++;
                            } else throw failure;
                        }
                    }
                    assertThat(responses).as("timely outcome control for HTTP " + status).isGreaterThanOrEqualTo(3);
                }
                assertThat(timeouts).isGreaterThanOrEqualTo(21);
                learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)));
                String recovered = "recovered-" + automatic;
                client.rewardOrThrow(LearnerRefusalAndHistoryTest.request(recovered));
                Thread.sleep(900); // every late response, including the 800ms cases, has had time to finish
                assertThat(events).noneMatch(s -> s.contains("onErrorDropped"));
                learner.verify(1, postRequestedFor(urlPathEqualTo("/policy/reward")).withRequestBody(containing(recovered)));
            }
        } finally {
            if (wasAutomatic) reactor.core.publisher.Hooks.enableAutomaticContextPropagation();
            else reactor.core.publisher.Hooks.disableAutomaticContextPropagation();
            logger.detachAppender(appender); appender.stop();
        }
    }
    @Test void timeoutsWhileReadingTheBodyReleaseConnectionsForLaterRewards() {
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)));
        var c = client(200);
        c.rewardOrThrow(LearnerRefusalAndHistoryTest.request("body-warm"));
        // Headers arrive promptly; the body outlives the whole-exchange budget. More calls than the pool's
        // capacity must each time out normally, then a healthy call must acquire a connection and finish.
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)
                .withBody("a long delayed response body").withChunkedDribbleDelay(4, 1200)));
        for (int i = 0; i < 12; i++) {
            String id = "body-late-" + i;
            assertThatThrownBy(() -> c.rewardOrThrow(LearnerRefusalAndHistoryTest.request(id)))
                    .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
        }
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)));
        c.rewardOrThrow(LearnerRefusalAndHistoryTest.request("body-recovered"));
        learner.verify(1, postRequestedFor(urlPathEqualTo("/policy/reward"))
                .withRequestBody(containing("body-recovered")));
    }

    @Test void closingTheRewardClientStopsItsResourcesAndRejectsFurtherNetworkWork() {
        learner.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(aResponse().withStatus(200)));
        var c = client(2000);
        c.rewardOrThrow(LearnerRefusalAndHistoryTest.request("before-close"));
        c.close();
        var loops = (reactor.netty.resources.LoopResources) org.springframework.test.util.ReflectionTestUtils.getField(c,"rewardLoops");
        var pool = (reactor.netty.resources.ConnectionProvider) org.springframework.test.util.ReflectionTestUtils.getField(c,"rewardConnections");
        assertThat(loops.isDisposed()).isTrue();
        assertThat(pool.isDisposed()).isTrue();
        c.close(); // idempotent destruction
        assertThatThrownBy(() -> c.rewardOrThrow(LearnerRefusalAndHistoryTest.request("after-close")))
                .isInstanceOf(RuntimeException.class);
        learner.verify(0, postRequestedFor(urlPathEqualTo("/policy/reward")).withRequestBody(containing("after-close")));
    }

}
