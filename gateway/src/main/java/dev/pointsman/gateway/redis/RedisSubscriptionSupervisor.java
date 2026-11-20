package dev.pointsman.gateway.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Starts the Redis pub/sub subscriptions in the background, so a Redis that is not there at boot
 * degrades the gateway instead of preventing it from starting.
 *
 * <p><b>The defect this fixes predates the change that exposed it.</b> Both listener containers
 * ({@code identityInvalidationContainer}, {@code registryChangedContainer}) auto-started with the
 * Spring context, and {@code RedisMessageListenerContainer.start()} throws when it cannot subscribe.
 * A thrown lifecycle start fails the context, so a gateway whose Redis was slow or briefly absent at
 * boot did not come up at all. Adding a 250ms command budget to the cache endpoint made that
 * reliably reproducible; it did not create it. A Redis restart while the gateway was starting would
 * always have done the same thing.
 *
 * <p><b>Why not booting is the wrong answer for these two in particular.</b> Their job is
 * invalidation: one evicts an identity from the local L1 when a key changes, the other reloads the
 * model registry snapshot. Without them the gateway serves from caches that go stale until their
 * TTL expires - meaningfully worse than working, and enormously better than an instance that will
 * not start. An invalidation channel is not a precondition for serving traffic; it is an
 * optimisation on how quickly a change propagates.
 *
 * <h2>What retry looks like, and when it gives up</h2>
 * <p><b>It does not give up</b>, and that is a ruling rather than an omission. The degraded state
 * persists for exactly as long as the subscription is missing, so an instance that stopped retrying
 * would serve stale identity and registry data until someone restarted it - the failure would
 * outlive its cause. Retrying forever costs one connection attempt per interval per instance.
 *
 * <p>The interval is jittered, following {@code CooldownCache}'s precedent for the same reason: N
 * replicas that all lost the same Redis will otherwise retry in lockstep and arrive together on the
 * server that just came back. Jitter spreads them across the window.
 *
 * <h2>What it says while degraded</h2>
 * <p>Every transition is logged once, never per attempt, and the degraded log line says what the
 * consequence is rather than only that something failed. This follows the rule the two silent
 * wiring holes established: a component with a working mode and a degraded mode announces which it
 * is in, because a stale cache with no signal is the same defect class as a feature wired to
 * something absent.
 */
@Component
public class RedisSubscriptionSupervisor implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RedisSubscriptionSupervisor.class);

    /** Base delay between attempts. Long enough not to hammer a Redis that is down, short enough
     *  that a recovery is picked up before a human notices the staleness. */
    static final long RETRY_BASE_MILLIS = 5_000L;

    /** How often every subscription is re-checked, live or not. */
    static final long RECHECK_MILLIS = 30_000L;

    private final Map<String, RedisMessageListenerContainer> containers;
    private final Set<String> live = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService retries =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "redis-subscription-supervisor");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean running;

    public RedisSubscriptionSupervisor(Map<String, RedisMessageListenerContainer> containers) {
        this.containers = containers;
    }

    /** The subscriptions that are connected right now. */
    public Set<String> liveSubscriptions() {
        return Set.copyOf(live);
    }

    /** The subscriptions that are not connected - each one an invalidation channel that is not
     *  arriving, so the cache it feeds is stale until its TTL expires. */
    public List<String> degradedSubscriptions() {
        return containers.keySet().stream().filter(n -> !live.contains(n)).sorted().toList();
    }

    @Override
    public void start() {
        running = true;
        if (containers.isEmpty()) {
            log.info("RedisSubscriptionSupervisor: no subscriptions to manage");
            return;
        }
        containers.keySet().forEach(this::attempt);
        // EVERY container is re-checked on a schedule, not only the ones that failed to start.
        //
        // The first version of this class only rescheduled a container after a FAILED attempt, so
        // once a subscription came up it was marked live and never looked at again. A subscription
        // that died later - a node failover, a topology change, a connection dropped and not
        // recovered - would have gone unnoticed forever while the supervisor kept reporting it as
        // live. That is the same shape as the two wiring holes: a thing that is not working looking
        // identical to a thing that is.
        //
        // It matters more under Redis Cluster, where the node holding a subscription can move
        // beneath it, which is why this landed before the cluster clients rather than after.
        retries.scheduleWithFixedDelay(this::recheckAll,
                RECHECK_MILLIS, RECHECK_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Re-attempts anything that is no longer running, and flips the announcement when one drops.
     *
     * <p>{@code isRunning()} is a coarse signal - the container reports its own view, and a
     * connection that is broken in a way the container has not yet noticed will still read as
     * running. It is the best signal available without reaching into Spring Data's internals, and a
     * coarse re-check is strictly better than the write-once behaviour it replaces.
     */
    private void recheckAll() {
        if (!running) {
            return;
        }
        for (String name : containers.keySet()) {
            RedisMessageListenerContainer container = containers.get(name);
            if (!container.isRunning() && live.remove(name)) {
                log.warn("Redis subscription '{}' has DROPPED - it was live and is not any more. The "
                        + "cache this channel invalidates will hold stale entries until their TTL "
                        + "expires while it is down. Re-attempting.", name);
            }
            if (!live.contains(name)) {
                attempt(name);
            }
        }
    }

    private void attempt(String name) {
        if (!running) {
            return;
        }
        RedisMessageListenerContainer container = containers.get(name);
        try {
            if (!container.isRunning()) {
                container.start();
            }
            if (live.add(name)) {
                log.info("Redis subscription '{}' is LIVE - invalidations arrive immediately", name);
            }
        } catch (Exception e) {
            if (live.remove(name) || !live.contains(name)) {
                // Transition to degraded, logged once per transition rather than per attempt.
                // Transition to degraded, logged once. The consequence is named because "failed to
                // subscribe" does not tell an operator what it costs them.
                log.warn("Redis subscription '{}' is NOT connected ({}). The gateway is serving; the "
                        + "cache this channel invalidates will hold stale entries until their TTL "
                        + "expires. Retrying every {}ms with jitter.",
                        name, e.getMessage(), RETRY_BASE_MILLIS);
            }
            schedule(name);
        }
    }

    private void schedule(String name) {
        if (!running) {
            return;
        }
        // Jittered, so replicas that lost the same Redis do not all arrive back together.
        long jitter = ThreadLocalRandom.current().nextLong(RETRY_BASE_MILLIS);
        retries.schedule(() -> attempt(name), RETRY_BASE_MILLIS + jitter, TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        running = false;
        retries.shutdownNow();
        containers.values().forEach(c -> {
            try {
                c.stop();
            } catch (Exception ignored) {
                // shutting down anyway
            }
        });
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** After the listener containers' own phase, so this owns starting them rather than racing. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
