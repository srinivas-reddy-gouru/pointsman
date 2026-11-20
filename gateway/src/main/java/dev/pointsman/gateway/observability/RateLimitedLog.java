package dev.pointsman.gateway.observability;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * At most one log line per key per interval, with the count of what was suppressed carried on the next line that
 * is allowed. For failures that recur every second for as long as their cause lasts (a replay batch that can never
 * delete its record, a budget reconcile refused by a store): one attributable line a minute is diagnosis; one a
 * second is a log that nobody reads. Counting the suppressed lines keeps the rate visible on the line itself.
 */
public final class RateLimitedLog {

    private final long intervalMillis;
    private final LongSupplier clock;
    private final Map<String, Long> lastAllowedAt = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> suppressed = new ConcurrentHashMap<>();

    public RateLimitedLog(long intervalMillis) {
        this(intervalMillis, System::currentTimeMillis);
    }

    RateLimitedLog(long intervalMillis, LongSupplier clock) {
        this.intervalMillis = intervalMillis;
        this.clock = clock;
    }

    /**
     * @return null when this occurrence is suppressed; otherwise a suffix for the line - empty on the first line of
     *         an interval with nothing suppressed before it, or " (+N suppressed since the previous line)".
     */
    public String allow(String key) {
        long now = clock.getAsLong();
        AtomicLong count = suppressed.computeIfAbsent(key, k -> new AtomicLong());
        Long last = lastAllowedAt.get(key);
        if (last != null && now - last < intervalMillis) {
            count.incrementAndGet();
            return null;
        }
        // Two threads may both see the interval elapsed; only the one that installs its stamp gets the line.
        if (last == null ? lastAllowedAt.putIfAbsent(key, now) != null : !lastAllowedAt.replace(key, last, now)) {
            count.incrementAndGet();
            return null;
        }
        long missed = count.getAndSet(0);
        return missed == 0 ? "" : " (+" + missed + " suppressed since the previous line)";
    }
}
