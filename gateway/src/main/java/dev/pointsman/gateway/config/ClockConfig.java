package dev.pointsman.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * The single source of "now" for time-<b>boundary</b> logic (fixed/sliding-window bucketing, token-bucket
 * refill, cooldown expiry, concurrency-slot eviction). Production wires {@link Clock#systemUTC()}; tests can
 * inject a mutable clock and advance it deterministically to cross a boundary WITHOUT sleeping — the TIME
 * axis the suite was structurally blind to (why-the-tests-missed-these §6).
 *
 * <p><b>Behaviour-neutral by construction:</b> {@code Clock.systemUTC().millis()} is documented-equivalent
 * to {@code System.currentTimeMillis()} and {@code .instant()} to {@code Instant.now()}, so wiring the seam
 * changes no production behaviour. The boundary readers keep a no-Clock convenience constructor that
 * delegates to {@code systemUTC()}, so existing manual test constructions are untouched.
 *
 * <p><b>Scope (deliberate):</b> the seam covers time that drives a BOUNDARY. It does NOT replace
 * {@code System.nanoTime()} latency stopwatches (elapsed measurement, not a boundary) or {@code Instant.now()}
 * audit/entity/log/response timestamps (records, not boundaries) — controlling those yields no axis test.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
