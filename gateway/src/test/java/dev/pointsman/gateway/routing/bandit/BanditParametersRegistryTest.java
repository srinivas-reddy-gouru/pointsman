package dev.pointsman.gateway.routing.bandit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * v1 qualification gate 4 (Q04.20, 25 September 2026): a learner restarted on a lost or replaced volume publishes a
 * LOWER version than the one every replica holds, and the replicas adopt it - the learner is authoritative, and a
 * gateway that refused would sample a frozen snapshot while its rewards trained a different store. Adoption silently
 * resets every learned posterior to its prior, so it must be counted and said: before this, the only trace was the
 * version gauge falling.
 */
class BanditParametersRegistryTest {

    private final PolicyClient client = mock(PolicyClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry registry = new BanditParametersRegistry(client, meters);
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void capture() {
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(BanditParametersRegistry.class)).addAppender(logs);
    }

    @AfterEach
    void release() {
        ((Logger) LoggerFactory.getLogger(BanditParametersRegistry.class)).detachAppender(logs);
    }

    private static BanditParameters version(long v) {
        return new BanditParameters(v, Map.of(), System.currentTimeMillis());
    }

    private double regressions() {
        return meters.get("gateway.bandit.params.version.regressions").counter().count();
    }

    @Test
    void aVersionThatGoesBackwardsIsAdoptedCountedAndSaid() {
        when(client.fetchParameters()).thenReturn(Optional.of(version(57)), Optional.of(version(0)));

        registry.poll();
        registry.poll();

        assertThat(registry.current().version()).isEqualTo(0);   // adopted: the learner is authoritative
        assertThat(regressions()).isEqualTo(1.0);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN)
                .extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(m -> assertThat(m).contains("version went backwards from 57 to 0"));
    }

    @Test
    void aFirstFetchAndForwardVersionsAreNotRegressions() {
        when(client.fetchParameters()).thenReturn(Optional.of(version(3)), Optional.of(version(3)),
                Optional.of(version(9)));

        registry.poll();
        registry.poll();
        registry.poll();

        assertThat(registry.current().version()).isEqualTo(9);
        assertThat(regressions()).isZero();   // registered at construction: a zero is exported, never absent
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneSatisfy(m -> assertThat(m).contains("went backwards"));
    }
}
