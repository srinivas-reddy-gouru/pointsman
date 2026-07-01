package io.illg.gateway.ratelimit;

/** A strategy whose {@code tryAcquire} always throws — used to simulate a Redis/store outage so the
 *  dimensions' fail-open / fail-closed policies can be exercised without killing a real container. */
final class ThrowingStrategy implements RateLimitStrategy {

    @Override
    public String name() {
        return "throwing";
    }

    @Override
    public Acquisition tryAcquire(CounterKey key, long cost, Limit limit) {
        throw new RuntimeException("simulated store outage");
    }

    @Override
    public void release(Acquisition acquisition) {
    }

    @Override
    public void adjust(Acquisition acquisition, long actualCost) {
    }
}
