package dev.pointsman.gateway.quality;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * STEP 3, B4: RETENTION FOR QUALITY EVIDENCE - OFF BY DEFAULT (decision D3-2: keep everything until an owner chooses
 * lifetimes). With it off nothing is deleted; the size gauge still reports each table so growth is visible.
 *
 * <p>When enabled, three tables, each by its own lifetime, in bounded batches (at most {@code max-batches} of
 * {@code batch-size} rows per table per run):
 * <ul>
 *   <li>{@code quality_events} older than {@code events-days} by ingestion - EXCEPT any event of a decision an audit
 *       job selected ({@code quality_audit_jobs}): those are the labels an audit-window epoch seals from, so they are
 *       adjudication evidence an ACTIVE or retained policy may cite, and stay;</li>
 *   <li>{@code quality_aux_attempts} older than {@code aux-attempts-days} by settlement - only SETTLED or RELEASED: a
 *       RESERVED or UNKNOWN attempt is unresolved spend and stays;</li>
 *   <li>{@code quality_audit_drops} hours older than {@code audit-drops-days}.</li>
 * </ul>
 * Epochs, policy versions, validators and audit jobs are never touched (they are the record of what was decided).
 */
@Component
public class QualityRetention {

    private static final Logger log = LoggerFactory.getLogger(QualityRetention.class);

    /** The protected-row rules, one per table: what a delete may never take. */
    static final String EVENTS_ELIGIBLE = "ingested_at < ? and not exists (select 1 from quality_audit_jobs j"
            + " where j.org_id = quality_events.org_id and j.decision_id = quality_events.decision_id)";
    static final String AUX_ELIGIBLE = "state in ('SETTLED', 'RELEASED') and settled_at is not null and settled_at < ?";
    static final String DROPS_ELIGIBLE = "hour_start < ?";

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final int eventsDays;
    private final int auxDays;
    private final int dropsDays;
    private final int batchSize;
    private final int maxBatches;
    private final Clock clock;
    private final MeterRegistry meters;
    private final Map<String, AtomicLong> rows = new LinkedHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired   // two constructors: this one is Spring's
    public QualityRetention(JdbcTemplate jdbc, MeterRegistry meters,
                            @Value("${pointsman.quality.retention.enabled:false}") boolean enabled,
                            @Value("${pointsman.quality.retention.events-days:365}") int eventsDays,
                            @Value("${pointsman.quality.retention.aux-attempts-days:730}") int auxDays,
                            @Value("${pointsman.quality.retention.audit-drops-days:90}") int dropsDays,
                            @Value("${pointsman.quality.retention.batch-size:1000}") int batchSize,
                            @Value("${pointsman.quality.retention.max-batches:100}") int maxBatches) {
        this(jdbc, meters, enabled, eventsDays, auxDays, dropsDays, batchSize, maxBatches, Clock.systemUTC());
    }

    QualityRetention(JdbcTemplate jdbc, MeterRegistry meters, boolean enabled, int eventsDays, int auxDays, int dropsDays,
                     int batchSize, int maxBatches, Clock clock) {
        if (enabled && (eventsDays < 1 || auxDays < 1 || dropsDays < 1 || batchSize < 1 || maxBatches < 1)) {
            throw new IllegalStateException("pointsman.quality.retention.*: lifetimes, batch-size and max-batches must be "
                    + "positive when retention is enabled");
        }
        this.jdbc = jdbc;
        this.meters = meters;
        this.enabled = enabled;
        this.eventsDays = eventsDays;
        this.auxDays = auxDays;
        this.dropsDays = dropsDays;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.clock = clock;
        for (String table : new String[] {"quality_events", "quality_aux_attempts", "quality_audit_drops"}) {
            AtomicLong v = new AtomicLong(-1);
            rows.put(table, v);
            Gauge.builder("pointsman.quality.retention.rows", v, AtomicLong::get).tag("table", table)
                    .description("Rows in a quality evidence table (retention off by default); -1 unread").register(meters);
            meters.counter("pointsman.quality.retention.deleted", "table", table);
        }
        if (enabled) {
            log.warn("Quality evidence retention ENABLED: quality_events after {} d (audit-selected decisions kept), "
                    + "quality_aux_attempts after {} d (resolved only), quality_audit_drops after {} d", eventsDays, auxDays,
                    dropsDays);
        }
    }

    /** The size gauge, hourly (and soon after start) whether or not retention is enabled. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    public void measure() {
        for (Map.Entry<String, AtomicLong> e : rows.entrySet()) {
            try {
                e.getValue().set(jdbc.queryForObject("select count(*) from " + e.getKey(), Long.class));
            } catch (RuntimeException unreadable) {
                e.getValue().set(-1);
            }
        }
    }

    /** One nightly run; returns rows deleted per table (empty when disabled). */
    @Scheduled(cron = "${pointsman.quality.retention.cron:0 20 4 * * *}")
    public Map<String, Long> purge() {
        Map<String, Long> deleted = new LinkedHashMap<>();
        if (!enabled) {
            return deleted;
        }
        long now = clock.millis();
        deleted.put("quality_events", purge("quality_events", "id", EVENTS_ELIGIBLE, now - days(eventsDays)));
        deleted.put("quality_aux_attempts", purge("quality_aux_attempts", "id", AUX_ELIGIBLE, now - days(auxDays)));
        deleted.put("quality_audit_drops", purge("quality_audit_drops", "ctid", DROPS_ELIGIBLE, now - days(dropsDays)));
        measure();
        log.info("quality evidence retention: deleted {}", deleted);
        return deleted;
    }

    private long purge(String table, String identity, String eligible, long cutoffMillis) {
        Timestamp cutoff = new Timestamp(cutoffMillis);
        long total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            int n = jdbc.update("delete from " + table + " where " + identity + " in (select " + identity + " from " + table
                    + " where " + eligible + " limit ?)", cutoff, batchSize);
            total += n;
            if (n < batchSize) break;
        }
        meters.counter("pointsman.quality.retention.deleted", "table", table).increment(total);
        return total;
    }

    private static long days(int d) {
        return Duration.ofDays(d).toMillis();
    }
}
