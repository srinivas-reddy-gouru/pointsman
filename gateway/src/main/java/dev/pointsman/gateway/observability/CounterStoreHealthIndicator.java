package dev.pointsman.gateway.observability;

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

import org.springframework.boot.actuate.health.Status;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The counter store's health, CHECKED rather than asserted. Before this indicator the store had
 * no health presence at all (the Redis auto-config and its indicator are excluded by design), so
 * a dead store read as UP - the exact overstatement the health slice removed.
 *
 * <p>CORRECTED RULING (the launch-board slice): a dead store is DEGRADED, not unready. The health
 * slice first put this indicator in the readiness group on the claim that admission fails closed;
 * the code says otherwise (LimitRuleEngine: "rate fails open, budget fails closed via oracle") -
 * SERVING CONTINUES on the durable ledger, estimate-only, with the check-then-act race the launch
 * board names. By this arc's own equal-degradation test the store is shared, every instance
 * degrades together, and unreadiness would remove all capacity while requests still serve. So:
 * DEGRADED on the aggregate, out of readiness, consequence named.
 *
 * <p>DISABLED is not DOWN: with {@code pointsman.redis.enabled=false} the store is a configured-away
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

    static final Status DEGRADED =
            new Status("DEGRADED", "counter store unreachable; serving continues degraded");

    private final LettuceConnectionFactory counterFactory;   // null = store disabled by config
    private final AtomicBoolean lastUp = new AtomicBoolean(true);
    /** Reported alongside reachability: a breaker that opens silently is the same defect class as
     *  a feature wired to something absent, and this codebase has closed two of those this week. */
    private final dev.pointsman.gateway.redis.RedisBreaker breaker;

    @Autowired
    public CounterStoreHealthIndicator(
            @Nullable @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterFactory,
            dev.pointsman.gateway.redis.RedisBreaker breaker) {
        this.counterFactory = counterFactory;
        this.breaker = breaker;
    }

    @Override
    public Health health() {
        if (counterFactory == null) {
            return Health.up()
                    .withDetail("enabled", false)
                    .withDetail("note", "counter store disabled by configuration "
                            + "(pointsman.redis.enabled=false) - announced at startup, limit writes refuse")
                    .build();
        }
        try (RedisConnection connection = counterFactory.getConnection()) {
            connection.ping();
            if (!lastUp.getAndSet(true)) {
                log.warn("counter store is REACHABLE again - atomic limit admission resumes");
            }
            return Health.up()
                    .withDetail("enabled", true)
                    .withDetail("breaker", breaker.state())
                    .build();
        } catch (RuntimeException e) {
            if (lastUp.getAndSet(false)) {
                log.warn("counter store UNREACHABLE - rate limits fail open; budget enforces "
                        + "estimate-only against the lagging ledger (check-then-act: concurrent "
                        + "requests can each pass before the writes land, so spend can overshoot; "
                        + "pointsman_budget_failclosed_active counts the window). Serving continues; the "
                        + "instance stays ready: {}", e.getMessage());
            }
            return Health.status(DEGRADED)
                    .withDetail("enabled", true)
                    .withDetail("consequence", "rate limits fail open; budget is estimate-only "
                            + "against the ledger with a check-then-act overshoot window "
                            + "(pointsman_budget_failclosed_active counts it)")
                    .withDetail("breaker", breaker.state())
                    .withDetail("error", e.getClass().getSimpleName() + ": " + e.getMessage())
                    .build();
        }
    }
}
