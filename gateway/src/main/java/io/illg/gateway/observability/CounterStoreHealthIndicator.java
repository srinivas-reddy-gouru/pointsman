package io.illg.gateway.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The counter store's health, CHECKED rather than asserted. Before this indicator the store had
 * no health presence at all (the Redis auto-config and its indicator are excluded by design), so
 * a dead store read as UP - the exact overstatement this slice exists to remove: budget and rate
 * admission fail closed when the store dies, which makes serving impossible, which is a
 * READINESS fact (the readiness group includes this indicator by name).
 *
 * <p>DISABLED is not DOWN: with {@code illg.redis.enabled=false} the store is a configured-away
 * dev posture, announced at startup and refused at the limit-write path - reporting it DOWN here
 * would mark every dev instance unready for a state it was told to be in. The indicator says
 * {@code enabled=false} and stays UP.
 *
 * <p>A store that dies LATER (the startup announcement's blind spot) is caught here on the next
 * probe, and the TRANSITION is logged - once per state change, never per probe.
 */
@Component("counterStoreHealthIndicator")
public class CounterStoreHealthIndicator implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(CounterStoreHealthIndicator.class);

    private final LettuceConnectionFactory counterFactory;   // null = store disabled by config
    private final AtomicBoolean lastUp = new AtomicBoolean(true);

    @Autowired
    public CounterStoreHealthIndicator(
            @Nullable @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterFactory) {
        this.counterFactory = counterFactory;
    }

    @Override
    public Health health() {
        if (counterFactory == null) {
            return Health.up()
                    .withDetail("enabled", false)
                    .withDetail("note", "counter store disabled by configuration "
                            + "(illg.redis.enabled=false) - announced at startup, limit writes refuse")
                    .build();
        }
        try (RedisConnection connection = counterFactory.getConnection()) {
            connection.ping();
            if (!lastUp.getAndSet(true)) {
                log.warn("counter store is REACHABLE again - limit admission resumes");
            }
            return Health.up().withDetail("enabled", true).build();
        } catch (RuntimeException e) {
            if (lastUp.getAndSet(false)) {
                log.warn("counter store UNREACHABLE - budget and rate admission fail closed, so "
                        + "this instance cannot serve; readiness turns false until the store returns: {}",
                        e.getMessage());
            }
            return Health.down()
                    .withDetail("enabled", true)
                    .withDetail("consequence", "admission fails closed - instance unready")
                    .withException(e)
                    .build();
        }
    }
}
