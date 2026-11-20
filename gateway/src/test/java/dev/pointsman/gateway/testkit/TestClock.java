package dev.pointsman.gateway.testkit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Phase-1 TIME-axis tooling — a mutable {@link Clock} a test controls. Advance it to cross a fixed-window
 * boundary, expire a TTL, or lift a cooldown <b>deterministically, without sleeping</b>. This is the seam
 * the suite was missing: 0 tests used a controllable clock, so B-4 had to be tested by manufacturing a
 * past-bucket key. Inject this via the boundary readers' Clock-accepting constructor.
 *
 * <p>Thread-safe enough for the concurrency harness: {@code now} is volatile; advancing is not atomic with
 * reads, which is exactly the point — a test decides when time moves.
 */
public final class TestClock extends Clock {

    private volatile Instant now;
    private final ZoneId zone;

    public TestClock(Instant start) {
        this(start, ZoneOffset.UTC);
    }

    public TestClock(Instant start, ZoneId zone) {
        this.now = start;
        this.zone = zone;
    }

    /** Start at a fixed epoch-millis (handy for fixed-window bucket math). */
    public static TestClock atEpochMillis(long epochMillis) {
        return new TestClock(Instant.ofEpochMilli(epochMillis));
    }

    /** A stable default start (2020-01-01T00:00:00Z) for tests that only care about deltas. */
    public static TestClock atDefault() {
        return new TestClock(Instant.parse("2020-01-01T00:00:00Z"));
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public long millis() {
        return now.toEpochMilli();
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId z) {
        return new TestClock(now, z);
    }

    /** Move time forward by {@code d}. */
    public void advance(Duration d) {
        now = now.plus(d);
    }

    public void advanceMillis(long ms) {
        now = now.plusMillis(ms);
    }

    public void advanceSeconds(long s) {
        now = now.plusSeconds(s);
    }

    /** Jump to an absolute instant. */
    public void setInstant(Instant i) {
        now = i;
    }
}
