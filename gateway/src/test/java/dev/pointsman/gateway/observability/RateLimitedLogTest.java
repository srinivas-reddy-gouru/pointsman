package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitedLogTest {

    @Test
    void oneLinePerIntervalPerKeyAndTheSuppressedCountRidesTheNextLine() {
        AtomicLong now = new AtomicLong(1_000);
        RateLimitedLog log = new RateLimitedLog(60_000, now::get);

        assertThat(log.allow("replay")).as("the first occurrence is logged").isEqualTo("");
        assertThat(log.allow("replay")).isNull();
        assertThat(log.allow("replay")).isNull();
        assertThat(log.allow("reconcile")).as("another key has its own interval").isEqualTo("");

        now.set(61_000);
        assertThat(log.allow("replay")).isEqualTo(" (+2 suppressed since the previous line)");
        assertThat(log.allow("replay")).isNull();

        now.set(200_000);
        assertThat(log.allow("replay")).isEqualTo(" (+1 suppressed since the previous line)");
        now.set(300_000);
        assertThat(log.allow("replay")).as("nothing was suppressed in between").isEqualTo("");
    }
}
