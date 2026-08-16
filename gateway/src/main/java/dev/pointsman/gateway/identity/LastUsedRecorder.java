package dev.pointsman.gateway.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records that a key was used - COARSELY (V37 semantics, no migration: the column has existed
 * since V1 with nothing writing it). A naive write per request would hammer one hot row many
 * times a minute for a fact nobody needs to the second; instead a busy key writes ONCE PER
 * WINDOW (default 1h), and the staleness decision reads nothing: a per-instance in-memory map
 * of when this instance last wrote each key answers it without touching the database or the
 * bundle caches.
 *
 * <h2>Precision, stated so nobody mistakes this for a request timestamp</h2>
 * The stored value is the time of the FIRST request in a window, per instance - it lags the
 * true last use by up to one window, and a multi-instance deployment writes up to once per
 * window per instance. That answers the question this exists for - "which keys has nobody
 * touched in months" - and nothing finer.
 *
 * <h2>The ruling: surface, never expire</h2>
 * NOTHING here (or anywhere) expires a key for being idle. An integration used once a quarter
 * is idle by every measure and entirely healthy; idle keys are REPORTED so a human can act.
 * {@code ApiKey.isActive} reads status and {@code expires_at}, never this column - pinned.
 *
 * <p>Recording is telemetry: a failure logs a warning and never fails the request.
 */
@Component
public class LastUsedRecorder {

    private static final Logger log = LoggerFactory.getLogger(LastUsedRecorder.class);

    private final JdbcTemplate jdbc;
    private final Duration window;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, Instant> lastWritten = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired   // two ctors exist: this is Spring's
    public LastUsedRecorder(JdbcTemplate jdbc,
                            @Value("${pointsman.auth.last-used-window:PT1H}") Duration window) {
        this(jdbc, window, Clock.systemUTC());
    }

    LastUsedRecorder(JdbcTemplate jdbc, Duration window, Clock clock) {   // test seam: a pinned clock
        this.jdbc = jdbc;
        this.window = window;
        this.clock = clock;
    }

    /** Called by the auth filter on ACCEPTED requests only. Null (anonymous) records nothing. */
    public void record(UUID keyId) {
        if (keyId == null) {
            return;
        }
        Instant now = clock.instant();
        Instant last = lastWritten.get(keyId);
        if (last != null && last.plus(window).isAfter(now)) {
            return;   // inside the window: the whole cost answer is this early return
        }
        try {
            jdbc.update("update api_keys set last_used_at = ? where id = ?", Timestamp.from(now), keyId);
            lastWritten.put(keyId, now);
        } catch (RuntimeException e) {
            log.warn("last_used_at write failed (telemetry only, request unaffected): {}", e.toString());
        }
    }
}
