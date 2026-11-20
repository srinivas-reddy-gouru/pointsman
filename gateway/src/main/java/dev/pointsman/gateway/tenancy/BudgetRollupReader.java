package dev.pointsman.gateway.tenancy;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Slice 3c — the ONE reader over the 3a {@code budget_rollup}, shared by the flat ops view (3b) and the
 * five drill lists (3c). Its job is to make "which window are we showing, and what did each entity spend in
 * it" a single definition, so the drill and the ops view can never disagree about the window
 * (M-WINDOW-CONSISTENT). Two operations, both scale-safe:
 *
 * <ul>
 *   <li>{@link #latestWindow()} — the most recent rolled-up window + its freshness, O(1) (index-scan-backward
 *       on {@code idx_rollup_window} + LIMIT 1). NOT wall-clock: anchoring to the latest PRESENT window means
 *       no empty-state flash in the seconds between a window tumble and the next job run.</li>
 *   <li>{@link #spendByEntity} — the batched {@code entity_id IN (:pageIds)} lookup for one page, O(page)
 *       (the proven {@code budget_rollup_pkey} point-set scan). One query per page, zero per-row.</li>
 * </ul>
 *
 * <p>The rollup is eventually consistent; {@link Freshness#asOf()} discloses when it was computed and
 * {@link #isStale} whether the shown window is behind the current wall-clock window (the disclosure the UI
 * renders only when true).
 */
@Service
public class BudgetRollupReader {

    private static final Logger log = LoggerFactory.getLogger(BudgetRollupReader.class);
    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    private final JdbcTemplate jdbc;
    private final long windowMillis;

    public BudgetRollupReader(JdbcTemplate jdbc, RateLimitProperties props) {
        this.jdbc = jdbc;
        this.windowMillis = props.getBudgetWindowMillis();
    }

    /**
     * The latest rolled-up window and its freshness — {@code null} when the job has never run, OR when the
     * rollup is unreadable. The rollup is <b>display-only</b>: it must NEVER break the authoritative drill
     * (the invariant-#1 philosophy, applied to the display layer). A read failure degrades to "no spend"
     * (the cell shows "—"), never a 500 on the limit-management surface.
     */
    public Freshness latestWindow() {
        try {
            return jdbc.query("select window_start, as_of from budget_rollup order by window_start desc limit 1",
                    rs -> rs.next()
                            ? new Freshness(rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant())
                            : null);
        } catch (DataAccessException e) {
            log.warn("budget_rollup unreadable — drill shows no spend (display-only, non-fatal): {}", e.toString());
            return null;
        }
    }

    /**
     * True when {@code windowStart} is behind the window {@code now} falls in — i.e. the shown data is a
     * previous window carried under a fresh {@code as_of} (a no-traffic current window). The UI discloses
     * "window of &lt;date&gt;" only in this case.
     */
    public boolean isStale(Instant windowStart, Instant now) {
        Instant current = Instant.ofEpochMilli((now.toEpochMilli() / windowMillis) * windowMillis);
        return windowStart.isBefore(current);
    }

    /**
     * Batched spend for a page of entities of one type in one window — the O(page) {@code entity_id IN}
     * lookup (all three PK columns pinned). Returns only the entities that HAVE a rollup row (activity that
     * window); an id absent from the map = no spend row (the cell's honest-$0 / unknown branch).
     */
    public Map<UUID, RollupView> spendByEntity(String entityType, Instant windowStart, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        List<UUID> idList = List.copyOf(ids);
        String placeholders = String.join(",", java.util.Collections.nCopies(idList.size(), "?"));
        Object[] args = new Object[idList.size() + 2];
        args[0] = entityType;
        args[1] = Timestamp.from(windowStart);
        for (int i = 0; i < idList.size(); i++) {
            args[i + 2] = idList.get(i);
        }
        Map<UUID, RollupView> out = new HashMap<>();
        jdbc.query("select entity_id, spend_micros, effective_budget_micros, utilization from budget_rollup "
                        + "where entity_type = ? and window_start = ? and entity_id in (" + placeholders + ")",
                rs -> {
                    Long effMicros = (Long) rs.getObject("effective_budget_micros");
                    out.put(rs.getObject("entity_id", UUID.class), new RollupView(
                            dollars(rs.getLong("spend_micros")),
                            effMicros == null ? null : dollars(effMicros),
                            (Double) rs.getObject("utilization")));
                },
                args);
        return out;
    }

    /**
     * The per-page rollup bundle a list endpoint needs in one call: the batched spend map (O(page)), the
     * page-level {@code as_of}, and the stale-window disclosure — all anchored to the SAME
     * {@link #latestWindow()} the ops view uses (M-WINDOW-CONSISTENT). {@code now} is passed for the
     * staleness comparison (testable).
     */
    public PageRollup pageRollup(String entityType, Collection<UUID> ids, Instant now) {
        Freshness f = latestWindow();                      // already null-safe (returns null on read failure)
        if (f == null) {
            return new PageRollup(Map.of(), null, null);   // job never ran / unreadable → no bar, no as_of
        }
        try {
            Instant stale = isStale(f.windowStart(), now) ? f.windowStart() : null;
            return new PageRollup(spendByEntity(entityType, f.windowStart(), ids), f.asOf(), stale);
        } catch (DataAccessException e) {
            log.warn("budget_rollup page read failed — drill shows no spend (display-only): {}", e.toString());
            return new PageRollup(Map.of(), null, null);
        }
    }

    /** One page's rollup: the batched spend by entity id, the freshness, and the stale-window (null=current). */
    public record PageRollup(Map<UUID, RollupView> spend, Instant asOf, Instant staleWindow) {
        public RollupView of(UUID entityId) {
            return spend.get(entityId);
        }
    }

    private static BigDecimal dollars(long micros) {
        return new BigDecimal(micros).divide(MICROS);
    }

    /** The latest window's start + freshness. All rows of a window share one {@code as_of} (3a rebuild). */
    public record Freshness(Instant windowStart, Instant asOf) { }

    /**
     * One entity's as-of-consistent spend triple (dollars). {@code effectiveUsd == null} = uncapped at the
     * rollup's {@code as_of}. This is the pair the bar renders — spend AND the effective it was measured
     * against, both from the same moment (M-BAR-DENOMINATOR-IS-ROLLUP), never the clamp's current effective.
     */
    public record RollupView(
            @JsonProperty("spend_usd") BigDecimal spendUsd,
            @JsonProperty("effective_usd") BigDecimal effectiveUsd,
            Double utilization) { }
}
