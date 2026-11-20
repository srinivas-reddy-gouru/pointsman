package dev.pointsman.gateway.identity;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The coarse last-used pins (the cost question's answer). Named mutations, proven RED then
 * restored:
 *
 *  - M-WRITE-EVERY-REQUEST - skip the window check (write on every request) and the
 *    within-window pin reddens: the sentinel value a mid-window write would clobber survives
 *    only because no write happens. This is the pin the whole cost question reduces to.
 *
 * The clock is a PINNED SEAM here - no assertion depends on the wall clock, which is also the
 * gate reasoning: a seamed clock cannot change what a test observes.
 */
@DataJpaTest
@ActiveProfiles("test")
class LastUsedRecorderTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired ApiKeyRepository apiKeys;

    /** A clock the test moves by hand. */
    private static final class SteppingClock extends Clock {
        private Instant now = Instant.parse("2026-08-06T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    private final SteppingClock clock = new SteppingClock();

    private UUID seedKey() {
        ApiKey key = new ApiKey("h-" + UUID.randomUUID(), "pointsman_test_00000000", KeyKind.SERVICE, null);
        return apiKeys.saveAndFlush(key).getId();
    }

    private Instant storedLastUsed(UUID keyId) {
        java.sql.Timestamp ts = jdbc.queryForObject(
                "select last_used_at from api_keys where id = ?", java.sql.Timestamp.class, keyId);
        return ts == null ? null : ts.toInstant();
    }

    @Test
    void aRequestRecordsTheKeysUse() {
        LastUsedRecorder recorder = new LastUsedRecorder(jdbc, Duration.ofHours(1), clock);
        UUID keyId = seedKey();
        assertThat(storedLastUsed(keyId)).as("phase-0 fact: nothing wrote it before").isNull();

        recorder.record(keyId);

        assertThat(storedLastUsed(keyId)).isEqualTo(clock.instant());
    }

    @Test
    void aSecondRequestInsideTheWindowRecordsNothing() {
        LastUsedRecorder recorder = new LastUsedRecorder(jdbc, Duration.ofHours(1), clock);
        UUID keyId = seedKey();
        recorder.record(keyId);

        // plant a sentinel a mid-window write would clobber - survival IS the proof of no write
        Instant sentinel = Instant.parse("2000-01-01T00:00:00Z");
        jdbc.update("update api_keys set last_used_at = ? where id = ?",
                java.sql.Timestamp.from(sentinel), keyId);

        clock.advance(Duration.ofMinutes(59));
        recorder.record(keyId);

        assertThat(storedLastUsed(keyId))
                .as("inside the window a busy key writes NOTHING - the whole cost answer")
                .isEqualTo(sentinel);
    }

    @Test
    void aRequestAfterTheWindowRecordsAgain() {
        LastUsedRecorder recorder = new LastUsedRecorder(jdbc, Duration.ofHours(1), clock);
        UUID keyId = seedKey();
        recorder.record(keyId);

        clock.advance(Duration.ofMinutes(61));
        recorder.record(keyId);

        assertThat(storedLastUsed(keyId)).isEqualTo(clock.instant());
    }

    @Test
    void anonymousRecordsNothing() {
        // The audit found this test asserted nothing: a recorder that wrote a row for the anonymous
        // identity would have passed. Now the claim in its name is checked - the table's set of
        // recorded timestamps is the same before and after.
        Long before = jdbc.queryForObject("select count(*) from api_keys where last_used_at is not null", Long.class);
        LastUsedRecorder recorder = new LastUsedRecorder(jdbc, Duration.ofHours(1), clock);
        recorder.record(null);
        Long after = jdbc.queryForObject("select count(*) from api_keys where last_used_at is not null", Long.class);
        assertThat(after).as("the anonymous identity has no key row, so nothing may be written").isEqualTo(before);
    }

    @Test
    void nothingExpiresAKeyForBeingIdle() {
        // The ruling: an integration used once a quarter is healthy - idle keys are surfaced,
        // never expired. isActive reads status + expires_at and NEVER this column.
        ApiKey idle = new ApiKey("h-idle", "pointsman_test_00000001", KeyKind.SERVICE, null);
        idle.setLastUsedAt(Instant.now().minus(365, ChronoUnit.DAYS));
        apiKeys.saveAndFlush(idle);

        assertThat(idle.isActive(Instant.now()))
                .as("a year idle and entirely healthy - expiry by heuristic is an outage")
                .isTrue();
    }
}
