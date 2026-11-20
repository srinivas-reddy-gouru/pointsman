package dev.pointsman.gateway.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The two new indicators, checked-not-asserted: a dead dependency must never read as up, a
 * disabled one must never read as dead, and each TRANSITION logs once - the late-death
 * announcement the startup announcer cannot give.
 */
class StoreAndPolicyIndicatorTest {

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    private void capture(Class<?> owner) {
        logger = (Logger) LoggerFactory.getLogger(owner);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        if (logger != null) {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("disabled store: UP with enabled=false - configured-away is a posture, not an outage")
    void disabledStoreReadsUp() {
        Health health = new CounterStoreHealthIndicator(null, new dev.pointsman.gateway.redis.RedisBreaker()).health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails().get("enabled")).isEqualTo(false);
    }

    @Test
    @DisplayName("a store that dies later: DEGRADED naming both budget modes, checked by a real ping, transition logged once")
    void deadStoreReadsDegradedAndLogsTransitionOnce() {
        capture(CounterStoreHealthIndicator.class);
        LettuceConnectionFactory dead = mock(LettuceConnectionFactory.class);
        when(dead.getConnection()).thenThrow(new IllegalStateException("connection refused"));
        CounterStoreHealthIndicator indicator = new CounterStoreHealthIndicator(dead, new dev.pointsman.gateway.redis.RedisBreaker());

        Health first = indicator.health();
        assertThat(first.getStatus().getCode())
                .as("uncapped traffic may continue - degraded, never DOWN, never UP")
                .isEqualTo("DEGRADED");
        assertThat(String.valueOf(first.getDetails().get("consequence")))
                .contains("failure-mode=deny refuses requests with enforcing spend caps")
                .contains("without reading the ledger")
                .contains("failure-mode=allow uses ledger estimates")
                .contains("check-then-act").contains("pointsman_budget_failclosed_active")
                .contains("budget_recovering in both modes");
        indicator.health();

        long transitions = appender.list.stream()
                .filter(e -> e.getFormattedMessage().contains("UNREACHABLE")).count();
        assertThat(transitions).as("one log per transition, never per probe").isEqualTo(1);
    }

    @Test
    @DisplayName("policy service unreachable: DEGRADED naming the fail-static consequence, never UP, never DOWN")
    void unreachablePolicyReadsDegraded() {
        capture(PolicyServiceHealthIndicator.class);
        // A port nothing listens on: the probe is real, the refusal immediate.
        PolicyServiceHealthIndicator indicator =
                new PolicyServiceHealthIndicator("http://localhost:59999", 300);

        Health first = indicator.health();
        assertThat(first.getStatus().getCode()).isEqualTo("DEGRADED");
        // The consequence detail is what monitoring reads and what gets pasted into an incident
        // channel - it must state the post-1b truth (fail-static on the last published snapshot,
        // learning stalled) and must NOT claim the pre-1b weighted-random fallback.
        assertThat(String.valueOf(first.getDetails().get("consequence")))
                .contains("last published posterior snapshot")
                .contains("STALLED")
                .doesNotContain("weighted random");

        indicator.health();
        long transitions = appender.list.stream()
                .filter(e -> e.getFormattedMessage().contains("STALLED")).count();
        assertThat(transitions).as("the differentiator going quiet is one log line, not spam").isEqualTo(1);
        assertThat(appender.list.stream()
                .anyMatch(e -> e.getFormattedMessage().contains("weighted random")))
                .as("the WARN read at 3am must not claim a fallback that does not happen")
                .isFalse();
    }
}
