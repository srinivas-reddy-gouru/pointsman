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
 * <p>A dead store is DEGRADED and outside readiness: removing every replica would also
 * remove capacity for uncapped traffic. Under the default DENY budget mode, requests with
 * enforcing caps (or unknown applicability) refuse without reading the ledger. ALLOW can use
 * historical ledger estimates and has a check-then-act overshoot window. Neither mode bypasses
 * a fence after counter-trust loss. Reachability alone therefore does not imply safe reopening.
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
            new Status("DEGRADED", "counter store unreachable; uncapped traffic may continue");

    private static final String CONSEQUENCE = "rate limits fail open; budget failure-mode=deny refuses requests with enforcing spend caps"
            + " or unknown cap applicability with budget_unverifiable, without reading the ledger;"
            + " failure-mode=allow uses ledger estimates with a check-then-act overshoot window;"
            + " lost counter trust refuses budget_recovering in both modes"
            + " (pointsman_budget_failclosed_active counts outage decisions, not current state)";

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
                log.warn("counter store is REACHABLE again - admission still depends on budget trust and store checks");
            }
            return Health.up()
                    .withDetail("enabled", true)
                    .withDetail("breaker", breaker.state())
                    .build();
        } catch (RuntimeException e) {
            if (lastUp.getAndSet(false)) {
                log.warn("counter store UNREACHABLE - {}. Readiness is unchanged: {}", CONSEQUENCE, e.getMessage());
            }
            return Health.status(DEGRADED)
                    .withDetail("enabled", true)
                    .withDetail("consequence", CONSEQUENCE)
                    .withDetail("breaker", breaker.state())
                    .withDetail("error", e.getClass().getSimpleName() + ": " + e.getMessage())
                    .build();
        }
    }
}
