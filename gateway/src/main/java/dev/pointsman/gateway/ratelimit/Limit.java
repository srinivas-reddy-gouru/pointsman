package dev.pointsman.gateway.ratelimit;

/**
 * A rate cap: {@code count} units per {@code windowMillis}. The unit is the strategy's "cost" — 1 per
 * request for RPM, the token count for TPM. Each strategy interprets it:
 * <ul>
 *   <li>token bucket — capacity = {@code count}, refill = {@code count / windowMillis} per ms (a full
 *       bucket drains and refills over one window);</li>
 *   <li>sliding / fixed window — at most {@code count} units per rolling/tumbling {@code windowMillis}.</li>
 * </ul>
 */
public record Limit(long count, long windowMillis) {

    public Limit {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be > 0");
        }
        if (windowMillis <= 0) {
            throw new IllegalArgumentException("windowMillis must be > 0");
        }
    }
}
