package dev.pointsman.gateway.ratelimit.recovery;

import dev.pointsman.gateway.ratelimit.BudgetTrustStore;
import dev.pointsman.gateway.ratelimit.LimitRuleEngine;
import dev.pointsman.gateway.ratelimit.ReservationManifest;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RESOLVES RESERVATIONS WHOSE OUTCOME WAS NEVER KNOWN (design 6a, R2; v1 qualification Q02.04, 24 September 2026).
 *
 * <p>A reserve whose reply was lost - the script ran, the gateway timed out - leaves its manifest rows UNKNOWN (or
 * PREPARED, when even that write failed), and until now its hold stayed on the counter to the end of the period: the
 * request was refused, nothing ever gave the hold back, and an operator could not attest it away. The twelve-hour
 * observation of 23 September ended with both cost counters 107,885 micros above the ledger, most plausibly this.
 *
 * <p>The reserve now records what it applied under the request's marker ({@code {tag}:rsv:<request id>}), atomically
 * with the reservation, and this resolver settles such rows through {@code reservation_release.lua}:
 * <ul>
 *   <li>marker {@code held}: the recorded amounts are given back exactly once - rows RELEASED;</li>
 *   <li>no marker, inside the trusted unchanged epoch and well inside the marker's lifetime: the reserve never applied;
 *       a tombstone makes a late-running reserve refuse instead of applying - rows REFUSED;</li>
 *   <li>already released or tombstoned: rows follow the marker (a repeat is harmless);</li>
 *   <li>anything else - the epoch moved on, the marker expired, the counters disagree - the hold stays where it is, the
 *       rows are marked {@code reserve_unresolved:<reason>} and counted, and a disagreement fences the tag. Absence of
 *       evidence is never read as "nothing was spent".</li>
 * </ul>
 *
 * <p>WHICH ROWS: only those of a request the LEDGER shows finished WITHOUT reaching a provider - a usage row for the
 * request and no provider dispatch. A request that went on (a WARN-only cost rule does not refuse on an unknown
 * reserve) may still settle, and giving its hold back underneath the settlement would subtract twice; its rows are
 * left for the operator ({@code reserve_unresolved:dispatched}). A request with no usage row yet is waited for until
 * half the marker's lifetime, then left ({@code no_terminal_record}). Runs only in the recovery mode (the applier's
 * gate), never on a Redis Cluster endpoint; concurrent resolvers are safe (the script is atomic and idempotent; the
 * row updates are guarded by state).
 */
@Component
public class ReservationResolver {

    private static final Logger log = LoggerFactory.getLogger(ReservationResolver.class);
    private static final dev.pointsman.gateway.observability.RateLimitedLog RESOLVE_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);
    static final String UNRESOLVED_PREFIX = "reserve_unresolved:";

    private final ReservationManifest manifest;
    private final JdbcTemplate jdbc;
    private final RedisScriptExecutor redis;
    private final BudgetTrustStore trust;
    private final MeterRegistry meters;
    private final boolean gate;
    private final long delayMs;
    private final long markerTtlMs;
    private final int batch;
    private final boolean active;
    private final AtomicLong unresolved = new AtomicLong();
    private volatile RedisScript<String> script;

    public ReservationResolver(ReservationManifest manifest, ObjectProvider<JdbcTemplate> jdbc,
                               ObjectProvider<RedisScriptExecutor> redis, ObjectProvider<BudgetTrustStore> trust,
                               MeterRegistry meters,
                               @Value("${pointsman.budget.reconcile.apply-enabled:false}") boolean gate,
                               @Value("${pointsman.budget.manifest.reserve-resolve-delay-ms:30000}") long delayMs,
                               @Value("${pointsman.budget.manifest.reserve-marker-ttl-ms:3600000}") long markerTtlMs,
                               @Value("${pointsman.budget.manifest.reserve-resolve-batch:200}") int batch) {
        if (delayMs < 1000 || batch < 1 || markerTtlMs < 60_000 || delayMs * 4 > markerTtlMs) {
            throw new IllegalStateException("pointsman.budget.manifest.reserve-resolve-delay-ms must be at least 1000 and"
                    + " at most a quarter of reserve-marker-ttl-ms (at least 60000); reserve-resolve-batch positive");
        }
        this.manifest = manifest;
        this.jdbc = jdbc.getIfAvailable();
        this.redis = redis.getIfAvailable();
        this.trust = trust.getIfAvailable();
        this.meters = meters;
        this.gate = gate;
        this.delayMs = delayMs;
        this.markerTtlMs = markerTtlMs;
        this.batch = batch;
        this.active = gate && manifest.enabled() && this.jdbc != null && this.redis != null && this.trust != null
                && !this.redis.clusterMode();
        meters.gauge("pointsman.budget.reservation.unresolved", unresolved);
        for (String outcome : new String[] {"released", "cancelled", "waiting", "unresolved"}) {
            meters.counter("pointsman.budget.reservation.resolved", "outcome", outcome);
        }
    }

    @Scheduled(initialDelayString = "${pointsman.budget.manifest.reserve-resolve-interval-ms:15000}",
               fixedDelayString = "${pointsman.budget.manifest.reserve-resolve-interval-ms:15000}")
    public void scheduled() {
        if (!active) return;
        try {
            pass();
        } catch (RuntimeException e) {
            meters.counter("pointsman.budget.reservation.resolve_errors").increment();
            String suffix = RESOLVE_LOG.allow("pass");
            if (suffix != null) log.warn("reservation resolver pass failed (the next pass retries): {}{}", e.toString(), suffix);
        }
    }

    public record Report(int released, int cancelled, int waiting, int unresolved) { }

    /** One bounded pass. Public: the deterministic seam for tests and drills. */
    public Report pass() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select request_id, counter_key, generation, state,"
                        + " (extract(epoch from (now() - created_at)) * 1000)::bigint as age_ms"
                        + " from counter_reservation where state in ('UNKNOWN', 'PREPARED') and request_id is not null"
                        + " and (apply_status is null or apply_status not like '" + UNRESOLVED_PREFIX + "%')"
                        + " and created_at < now() - (? * interval '1 millisecond')"
                        + " order by created_at limit ?", delayMs, batch);
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            UUID requestId = (UUID) r.get("request_id");
            String counterKey = (String) r.get("counter_key");
            String tag = tagOf(counterKey);
            if (tag == null) continue;
            long generation = ((Number) r.get("generation")).longValue();
            Group g = groups.computeIfAbsent(requestId + "|" + tag + "|" + generation,
                    k -> new Group(requestId, tag, generation));
            g.counterKeys.add(counterKey);
            g.ageMs = Math.max(g.ageMs, ((Number) r.get("age_ms")).longValue());
        }
        int released = 0, cancelled = 0, waiting = 0, left = 0;
        for (Group g : groups.values()) {
            switch (resolve(g)) {
                case "released" -> released++;
                case "cancelled" -> cancelled++;
                case "waiting" -> waiting++;
                default -> left++;
            }
        }
        for (Group g : pendingReleases()) {
            if (finishRelease(g).equals("released")) released++;
            else left++;
        }
        unresolved.set(countUnresolved());
        return new Report(released, cancelled, waiting, left);
    }

    /**
     * RELEASES WHOSE STORE CALL FAILED (v1 qualification gate 2 pause drill, 25 September 2026). The live release path
     * writes its rows RELEASED with {@code release_pending} - the durable intent - before the counter moves, and records
     * the outcome after; rows still pending after the delay are finished here through the marker, in release mode (the
     * reserve was ADMITTED, so the hold certainly applied: a missing marker is expiry, never "nothing applied"). No
     * ledger condition: the release is the gateway's own terminal decision for the request, nothing settles after it.
     */
    private List<Group> pendingReleases() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select request_id, counter_key, generation from counter_reservation where state = 'RELEASED'"
                        + " and apply_status = '" + ReservationManifest.RELEASE_PENDING + "' and request_id is not null"
                        + " and updated_at < now() - (? * interval '1 millisecond') order by updated_at limit ?", delayMs, batch);
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            UUID requestId = (UUID) r.get("request_id");
            String counterKey = (String) r.get("counter_key");
            String tag = tagOf(counterKey);
            if (tag == null) continue;
            long generation = ((Number) r.get("generation")).longValue();
            groups.computeIfAbsent(requestId + "|" + tag + "|" + generation, k -> new Group(requestId, tag, generation))
                    .counterKeys.add(counterKey);
        }
        return new ArrayList<>(groups.values());
    }

    private String finishRelease(Group g) {
        String status = runScript(g, "release");
        String outcome = switch (status) {
            case "released", "already_released" -> "released";
            case "marker_missing" -> UNRESOLVED_PREFIX + "marker_expired";
            default -> UNRESOLVED_PREFIX + status;
        };
        jdbc.update("update counter_reservation set apply_status = ?, updated_at = now() where request_id = ? and generation = ?"
                        + " and counter_key = any(?) and state = 'RELEASED' and apply_status = '" + ReservationManifest.RELEASE_PENDING + "'",
                outcome, g.requestId, g.generation, g.counterKeys.toArray(String[]::new));
        if (outcome.equals("released")) {
            meters.counter("pointsman.budget.reservation.resolved", "outcome", "released").increment();
            return "released";
        }
        meters.counter("pointsman.budget.reservation.resolved", "outcome", "unresolved").increment();
        boolean fence = !status.equals("marker_missing") && !status.equals("epoch_missing")
                && !status.equals("run_id_mismatch") && !status.equals("generation_mismatch");
        if (fence) {
            trust.fence(g.tag, g.generation, BudgetTrustStore.FenceReason.RECONCILE_PRESERVED);
        }
        String suffix = RESOLVE_LOG.allow("release:" + status);
        if (suffix != null) {
            log.warn("pending release of request {} on tag {} generation {} left UNRESOLVED ({}): its hold stays on the"
                    + " counter{}; resolve it with the recovery procedure{}", g.requestId, g.tag, g.generation, status,
                    fence ? " and the tag is fenced" : "", suffix);
        }
        return "unresolved";
    }

    private String runScript(Group g, String mode) {
        List<String> keys = new ArrayList<>(3 + g.counterKeys.size());
        keys.add(LimitRuleEngine.reserveMarkerKey(g.tag, g.requestId));
        keys.add("{" + g.tag + "}:budget:epoch");
        keys.add("{" + g.tag + "}:budget:counters");
        keys.addAll(g.counterKeys);
        RedisScript<String> s = script;
        if (s == null) script = s = redis.stringScript("lua/reservation_release.lua");
        return String.valueOf(redis.evalString(s, keys, mode, Long.toString(g.generation), Long.toString(markerTtlMs)));
    }

    private String resolve(Group g) {
        boolean dispatched = Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from provider_dispatches where request_id = ?)", Boolean.class, g.requestId));
        if (dispatched) {
            return leave(g, "dispatched", false);
        }
        boolean finished = Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from usage_events where request_id = ?)", Boolean.class, g.requestId));
        boolean young = g.ageMs < markerTtlMs / 2;
        if (!finished) {
            if (young) {
                meters.counter("pointsman.budget.reservation.resolved", "outcome", "waiting").increment();
                return "waiting";
            }
            return leave(g, "no_terminal_record", false);
        }
        // Absence of a marker is read as "never applied" only while the marker could not yet have expired.
        String status = runScript(g, young ? "resolve" : "release");
        return switch (status) {
            case "released", "already_released" -> transition(g, "RELEASED", "released", status);
            case "cancelled", "already_cancelled" -> transition(g, "REFUSED", "cancelled", status);
            case "marker_missing" -> leave(g, "marker_expired", false);
            case "epoch_missing", "run_id_mismatch", "generation_mismatch" -> leave(g, status, false);
            default -> leave(g, status, true);
        };
    }

    private String transition(Group g, String state, String outcome, String status) {
        jdbc.update("update counter_reservation set state = ?, apply_status = ?, updated_at = now()"
                        + " where request_id = ? and generation = ? and counter_key = any(?) and state in ('UNKNOWN', 'PREPARED')",
                state, "reserve_" + status, g.requestId, g.generation, g.counterKeys.toArray(String[]::new));
        meters.counter("pointsman.budget.reservation.resolved", "outcome", outcome).increment();
        return outcome;
    }

    private String leave(Group g, String reason, boolean fence) {
        jdbc.update("update counter_reservation set apply_status = ?, updated_at = now()"
                        + " where request_id = ? and generation = ? and counter_key = any(?) and state in ('UNKNOWN', 'PREPARED')",
                UNRESOLVED_PREFIX + reason, g.requestId, g.generation, g.counterKeys.toArray(String[]::new));
        meters.counter("pointsman.budget.reservation.resolved", "outcome", "unresolved").increment();
        if (fence) {
            trust.fence(g.tag, g.generation, BudgetTrustStore.FenceReason.RECONCILE_PRESERVED);
        }
        String suffix = RESOLVE_LOG.allow(reason);
        if (suffix != null) {
            log.warn("reservation of request {} on tag {} generation {} left UNRESOLVED ({}): its hold stays on the"
                    + " counter{}; resolve it with the recovery procedure{}", g.requestId, g.tag, g.generation, reason,
                    fence ? " and the tag is fenced" : "", suffix);
        }
        return "unresolved";
    }

    private long countUnresolved() {
        Long n = jdbc.queryForObject("select count(*) from counter_reservation where state in ('UNKNOWN', 'PREPARED', 'RELEASED')"
                + " and apply_status like '" + UNRESOLVED_PREFIX + "%'", Long.class);
        return n == null ? 0 : n;
    }

    /** The tag of a {tag}:... counter key, or null. */
    static String tagOf(String counterKey) {
        if (counterKey == null || !counterKey.startsWith("{")) return null;
        int close = counterKey.indexOf('}');
        return close > 1 ? counterKey.substring(1, close) : null;
    }

    private static final class Group {
        final UUID requestId;
        final String tag;
        final long generation;
        final List<String> counterKeys = new ArrayList<>();
        long ageMs;

        Group(UUID requestId, String tag, long generation) {
            this.requestId = requestId;
            this.tag = tag;
            this.generation = generation;
        }
    }
}
