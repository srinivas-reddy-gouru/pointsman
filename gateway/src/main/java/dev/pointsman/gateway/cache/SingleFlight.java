package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Single-flight (request coalescing) for the cache-miss path: when several <em>identical</em> requests
 * miss at the same instant, only the first ("leader") calls the provider — the rest ("followers") wait
 * for and share its result instead of stampeding the upstream. Prevents the thundering-herd that turns
 * one cold popular prompt into N simultaneous provider calls.
 *
 * <p>Applied (by {@link CacheService}) only to <strong>deterministic</strong> requests — sharing one
 * sample across {@code temperature > 0} callers would be wrong, since each wants its own draw.
 *
 * <p><strong>Fail-safe:</strong> a follower never hangs — if the leader fails, is interrupted, or
 * exceeds the wait timeout, the follower simply computes the work itself. The leader always cleans up
 * its in-flight entry, so the map only ever holds genuinely active computations.
 */
@Component
public class SingleFlight {

    private static final Logger log = LoggerFactory.getLogger(SingleFlight.class);

    /** Result of a coalesced compute: the response, and whether <em>this</em> caller was a follower. */
    public record Outcome(ChatCompletionResponse response, boolean coalesced) { }

    /** The generic shape of {@link Outcome}: whatever the leader computed, shared with the followers.
     *  The controller shares its {@code Execution} (the response AND the settlement value), so a
     *  follower learns the leader's attempt id and can write its row as COALESCED against it
     *  (September 2026 review, R1) instead of pricing a call it never made. */
    public record Shared<T>(T value, boolean coalesced) { }

    private final ConcurrentMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();

    /** Followers currently waiting on a leader: an observable state (campaign 73), so a test can wait for a follower
     *  to have JOINED a flight instead of assuming it has after some time. */
    private final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger();

    public int followersWaiting() {
        return waiting.get();
    }
    private final long followerTimeoutMs;

    public SingleFlight(@Value("${pointsman.cache.single-flight.follower-timeout-ms:60000}") long followerTimeoutMs) {
        this.followerTimeoutMs = followerTimeoutMs;
    }

    /**
     * Run {@code work} once per {@code key} across concurrent callers. The leader executes it; followers
     * wait for and share the leader's result (or compute themselves if the leader doesn't deliver).
     */
    public Outcome run(String key, Supplier<ChatCompletionResponse> work) {
        Shared<ChatCompletionResponse> shared = share(key, work);
        return new Outcome(shared.value(), shared.coalesced());
    }

    /** {@link #run} for any value: the leader's {@code T} is what every follower receives. */
    @SuppressWarnings("unchecked")
    public <T> Shared<T> share(String key, Supplier<T> work) {
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> leader = inFlight.computeIfAbsent(key, k -> mine);

        if (leader != mine) {
            // ── Follower: wait for the leader rather than calling the provider ──
            waiting.incrementAndGet();
            try {
                return new Shared<>((T) leader.get(followerTimeoutMs, TimeUnit.MILLISECONDS), true);
            } catch (TimeoutException | ExecutionException e) {
                log.debug("single-flight leader did not deliver (computing locally): {}", e.toString());
                return new Shared<>(work.get(), false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Shared<>(work.get(), false);
            } finally {
                waiting.decrementAndGet();
            }
        }

        // ── Leader: compute once, publish to followers, always clean up ──
        try {
            T result = work.get();
            mine.complete(result);
            return new Shared<>(result, false);
        } catch (RuntimeException e) {
            mine.completeExceptionally(e); // followers fall back to computing themselves
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }
}
