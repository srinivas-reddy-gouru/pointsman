package dev.pointsman.gateway.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The counter store's circuit breaker: stops every request paying the command budget when Redis is
 * hanging rather than down.
 *
 * <p><b>Why this is separate from the command timeout, which is the thing it is easy to conflate.</b>
 * A timeout bounds ONE call. A breaker bounds the SYSTEM. With a 250ms budget and no breaker, a
 * Redis that accepts connections and never answers costs every request 250ms, forever, across every
 * instance - and those attempts are themselves load on a server that is already struggling. The
 * timeout decides how long each attempt wastes; the breaker decides whether to attempt at all.
 *
 * <h2>It fast-fails by THROWING, and that is load-bearing rather than stylistic</h2>
 * <p>{@code LimitRuleEngine.attempt} catches {@code Throwable}, sets {@code storeErrored}, and that
 * one flag is what routes budgets to the durable ledger oracle while rates fail open. A breaker
 * that throws enters exactly that branch, so <b>the fail-open/fail-closed asymmetry is preserved by
 * construction</b> rather than by remembering to re-implement it here.
 *
 * <p>A sentinel return value would need every caller to handle it correctly, and a caller that
 * forgot would silently convert a fail-closed money control into a fail-open one - the most
 * expensive mistake available in this subsystem. Throwing makes the correct handling the default
 * and the incorrect handling impossible to write by omission.
 *
 * <h2>Only health failures count</h2>
 * <p>A connection refused, a pool exhaustion or a command timeout says something about Redis. A
 * script returning an unexpected shape says something about the request that made it. Counting the
 * second kind would let one malformed call trip the breaker for everyone, so the classification is
 * explicit and deliberately narrow. This distinction is the sharpest thing in LiteLLM's
 * implementation and is worth copying exactly.
 *
 * <p><b>What is NOT copied from theirs:</b> their breaker has no durable fallback - failed
 * operations raise or log and recovery depends on Redis alone. Here, budgets fall back to the
 * ledger, which is authoritative for spend. Importing their pattern must not import their weaker
 * posture.
 */
@Component
public class RedisBreaker {

    private static final Logger log = LoggerFactory.getLogger(RedisBreaker.class);

    /** Shipped consecutive health failures before the circuit opens
     *  ({@code pointsman.redis.breaker.failure-threshold}, lifted 2026-09-02). */
    static final int FAILURE_THRESHOLD = 5;

    /** Shipped open window before one probe is admitted ({@code pointsman.redis.breaker.open-ms}). One second since
     *  v1 qualification (26 September 2026): with budgets failing closed, the open window is how long capped traffic
     *  is refused after a stall, and ten seconds turned one 280 ms counter-store stall into 445 refusals. A real
     *  outage is re-probed every second, one probe at a time. */
    static final long OPEN_MILLIS = 1_000L;

    private final int failureThreshold;
    private final long openMillis;

    /** The shipped breaker: five failures, one second. */
    public RedisBreaker() {
        this(FAILURE_THRESHOLD, OPEN_MILLIS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RedisBreaker(@org.springframework.beans.factory.annotation.Value("${pointsman.redis.breaker.failure-threshold:5}") int failureThreshold,
                        @org.springframework.beans.factory.annotation.Value("${pointsman.redis.breaker.open-ms:1000}") long openMillis) {
        if (failureThreshold < 1 || openMillis < 1) {
            throw new IllegalArgumentException("pointsman.redis.breaker.failure-threshold and open-ms must be "
                    + "positive, were " + failureThreshold + " / " + openMillis);
        }
        this.failureThreshold = failureThreshold;
        this.openMillis = openMillis;
    }

    public int failureThreshold() {
        return failureThreshold;
    }

    public long openMillis() {
        return openMillis;
    }

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong openedAt = new AtomicLong(0);
    /** Set while a half-open probe is in flight, so exactly one request probes rather than all. */
    private final java.util.concurrent.atomic.AtomicBoolean probing =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** open | half-open | closed - for the health surface. */
    public String state() {
        long opened = openedAt.get();
        if (opened == 0) {
            return "closed";
        }
        return System.currentTimeMillis() - opened >= openMillis ? "half-open" : "open";
    }

    public boolean isClosed() {
        return openedAt.get() == 0;
    }

    /**
     * Runs {@code body} unless the circuit is open.
     *
     * @throws RedisBreakerOpenException when the circuit is open - a {@code RuntimeException}, so it
     *         lands in the callers' existing catch blocks and takes their existing degraded path
     */
    public <T> T call(String operation, Supplier<T> body) {
        long opened = openedAt.get();
        if (opened != 0) {
            boolean elapsed = System.currentTimeMillis() - opened >= openMillis;
            // Half-open admits exactly one probe. Every other request keeps fast-failing, so a
            // recovering Redis sees one connection per breaker rather than the full arrival rate.
            if (!elapsed || !probing.compareAndSet(false, true)) {
                throw new RedisBreakerOpenException(operation);
            }
        }
        try {
            T result = body.get();
            onSuccess();
            return result;
        } catch (RuntimeException e) {
            if (isHealthFailure(e)) {
                onHealthFailure(e);
            }
            throw e;
        } finally {
            probing.set(false);
        }
    }

    /** Run when the circuit goes open -> closed. See {@link #onClose}. */
    private final java.util.List<Runnable> closeListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Register work for the moment the circuit CLOSES. The budget fence's store checks use this to re-inspect a
     * store that has started answering, instead of leaving budgets fenced until the next scheduled sweep.
     *
     * <p>Listeners run ON THE REQUEST THREAD that closed the circuit, so a listener must hand off and return; it
     * must never block or perform I/O. A listener that throws is logged and swallowed - the request that happened
     * to close the breaker is not the place to surface a bookkeeping failure.
     */
    public void onClose(Runnable listener) {
        closeListeners.add(listener);
    }

    private void onSuccess() {
        consecutiveFailures.set(0);
        if (openedAt.getAndSet(0) != 0) {
            log.info("Redis counter-store breaker CLOSED - the store answered, normal operation resumes");
            for (Runnable listener : closeListeners) {
                try {
                    listener.run();
                } catch (RuntimeException e) {
                    log.warn("A breaker close listener failed: {}", e.toString());
                }
            }
        }
    }

    private void onHealthFailure(RuntimeException e) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= failureThreshold && openedAt.compareAndSet(0, System.currentTimeMillis())) {
            log.warn("Redis counter-store breaker OPEN after {} consecutive health failures ({}). "
                    + "Calls fast-fail for {}ms. Rate limits fail OPEN and budgets fail CLOSED "
                    + "through the durable ledger, so serving continues and spend stays bounded.",
                    failures, e.toString(), openMillis);
        } else if (openedAt.get() != 0) {
            // A half-open probe failed. Re-open the window rather than letting probes stream.
            openedAt.set(System.currentTimeMillis());
        }
    }

    /**
     * Whether {@code t} says something about REDIS rather than about the request. Connection
     * refused, pool exhaustion and command timeouts are the store's health; anything else is the
     * caller's problem and must not trip the circuit for everybody.
     */
    static boolean isHealthFailure(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof QueryTimeoutException
                    || c instanceof DataAccessResourceFailureException
                    || c instanceof java.net.ConnectException
                    || c instanceof io.lettuce.core.RedisConnectionException
                    || c instanceof io.lettuce.core.RedisCommandTimeoutException) {
                return true;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }

    /** Thrown when the circuit is open. A RuntimeException on purpose - see the class javadoc. */
    public static class RedisBreakerOpenException extends RuntimeException {
        RedisBreakerOpenException(String operation) {
            super("Redis counter-store breaker is open - skipping " + operation);
        }
    }
}
