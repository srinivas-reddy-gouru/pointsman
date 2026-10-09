package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * THE RESTORE BOUNDARY (batch 45, P1 / D-R4; design {@code P1-DESIGN.md}): what a tag with NO budget trust row starts
 * as. The one consumer is {@link JdbcBudgetTrustStore}'s first-sight insert; this class is the only place that decides.
 *
 * <h2>Why a boundary is needed</h2>
 * A missing trust row means "no budgeted spend ever" on an intact database: the row is written at the tag's first
 * budgeted reservation. After PostgreSQL is restored from a backup older than that first reservation, and the counter
 * Redis is lost too, the same absence hides the spend between the backup and the failure, and generation 1 starting at
 * zero grants it again. The two states are indistinguishable from the stores themselves.
 *
 * <h2>The rule</h2>
 * While a boundary is OPEN, a tag first seen without a row starts RECOVERING (refused 503 budget_recovering before any
 * dispatch, reopened only by attestation) when the boundary's MEMBERSHIP lists its scope - the scopes that existed when
 * the boundary was recorded, captured in the same transaction (V62) - or when its scope cannot be established (the
 * platform tag, a non-scope tag, no scope row), or when an open boundary predates membership (V61; it holds every
 * first-sight tag). Otherwise it starts TRUSTED as before, so tenants created after every open boundary are not held.
 * Review 46 (R46-1): the decision no longer compares timestamps. {@code scopes.created_at} and {@code boundary_at} come
 * from different wall clocks, possibly different hosts, so a forward-dated or equal timestamp or a clock stepped back
 * could make a tenant that existed at the restore look new. Membership is a fact about rows, not about clocks.
 *
 * <h2>How a boundary is recorded, before traffic can use the affected tags</h2>
 * <ul>
 *   <li>DECLARED_RESTORE - the restore procedure starts the gateway with {@code pointsman.budget.recovery.restore-id};
 *       recorded at startup before the server accepts requests, idempotent per id. Startup FAILS if it cannot be
 *       recorded: a declared restore never serves without its boundary.</li>
 *   <li>COUNTER_STORE_LOSS - before the first TRUSTED first-sight insert under a Redis run id, the counter store is
 *       checked once: a recently ACTIVE tag whose epoch hash is missing is a loss. Run at boot and again lazily, so no
 *       generation-1 TRUSTED row is created against an unchecked counter store. A deployment with no ACTIVE epoch at all
 *       gives this check nothing to see: the declared restore id is the supported step, not this.</li>
 * </ul>
 * Closing (R46-2): only a COUNTER_STORE_LOSS boundary can be closed - the operator's statement that the database was
 * NOT restored, so its first-sight holds were false positives; it stops the boundary holding tags first seen later and
 * never reopens a held tag. A DECLARED_RESTORE boundary cannot be closed: its unseen members are protected lazily, at
 * their first budgeted request, and closing it first would trust them at zero. It stays open; each member is resolved
 * by attestation when it is first seen. The same restore id at a restart is the SAME incident (a no-op); every new
 * restore must use a NEW id, because a reused id keeps the old membership and would not list scopes created since.
 */
@Component
public class BudgetRecoveryBoundary implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(BudgetRecoveryBoundary.class);

    /** How many recently activated tags the loss check samples. Any missing epoch after a durable ACTIVE is a loss. */
    static final int LOSS_SAMPLE = 256;

    public enum Source { DECLARED_RESTORE, COUNTER_STORE_LOSS }

    /** What a tag first seen without a trust row starts as, and the boundary that decided it (null = none). */
    public record Initial(String state, UUID boundaryId) {
        static final Initial TRUSTED = new Initial("TRUSTED", null);

        public boolean held() {
            return "RECOVERING".equals(state);
        }
    }

    @com.fasterxml.jackson.databind.annotation.JsonNaming(com.fasterxml.jackson.databind.PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Boundary(UUID id, String source, String sourceRef, Instant boundaryAt, Instant recordedAt,
                           Instant closedAt, String closedBy, String closedReason, boolean membershipRecorded,
                           long memberScopes) { }

    private final JdbcTemplate jdbc;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final MeterRegistry meters;
    private final Clock clock;
    private final String declaredRestoreId;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final AtomicReference<String> checkedRunId = new AtomicReference<>();

    @org.springframework.beans.factory.annotation.Autowired
    public BudgetRecoveryBoundary(JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx,
                                  ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters,
                                  @Value("${pointsman.budget.recovery.restore-id:}") String declaredRestoreId) {
        this(jdbc, tx, redis, meters, Clock.systemUTC(), declaredRestoreId);
    }

    BudgetRecoveryBoundary(JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx,
                           ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters, Clock clock,
                           String declaredRestoreId) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.redis = redis;
        this.meters = meters;
        this.clock = clock;
        this.declaredRestoreId = declaredRestoreId == null ? "" : declaredRestoreId.trim();
    }

    /** Before the server accepts requests: record a declared restore (or fail startup), then check the counter store. */
    @Override
    public void afterSingletonsInstantiated() {
        if (!declaredRestoreId.isEmpty()) {
            try {
                record(Source.DECLARED_RESTORE, declaredRestoreId);
            } catch (RuntimeException e) {
                throw new IllegalStateException("pointsman.budget.recovery.restore-id=" + declaredRestoreId
                        + " is set but its recovery boundary could not be recorded; refusing to start, because a "
                        + "declared restore must never serve without it", e);
            }
        }
        try {
            checkCounterStore();
        } catch (RuntimeException e) {
            log.warn("budget recovery: counter-store loss check not run at startup ({}); it runs before the first "
                    + "first-sight trust row instead", e.toString());
        }
    }

    /**
     * THE ONE DECISION: the initial state of a tag that has no trust row. Runs the counter-store check first (a failure
     * propagates, so the caller's reservation fails closed rather than trusting an unchecked store).
     */
    public Initial initialState(String tag) {
        checkCounterStore();
        List<Map<String, Object>> open = jdbc.queryForList("select id, source, membership_recorded from "
                + "budget_recovery_boundary where closed_at is null order by recorded_at desc");
        if (open.isEmpty()) {
            return Initial.TRUSTED;
        }
        UUID scope = scopeOf(tag);
        Map<String, Object> holding = null;
        String why = null;
        if (scope == null) {
            holding = open.get(0);
            why = "is not a scope (no membership can list it)";
        } else {
            for (Map<String, Object> b : open) {
                if (!Boolean.TRUE.equals(b.get("membership_recorded"))) {
                    holding = b;
                    why = "met an open boundary recorded without membership (it holds every first-sight tag)";
                    break;
                }
                Integer member = jdbc.queryForObject("select count(*) from budget_recovery_scope where boundary_id = ? "
                        + "and scope_id = ?", Integer.class, b.get("id"), scope);
                if (member != null && member > 0) {
                    holding = b;
                    why = "existed when the open recovery boundary was recorded";
                    break;
                }
            }
            if (holding == null) {
                Integer exists = jdbc.queryForObject("select count(*) from scopes where id = ?", Integer.class, scope);
                if (exists == null || exists == 0) {
                    holding = open.get(0);
                    why = "has no scope row, so whether it existed at the boundary cannot be established";
                }
            }
        }
        if (holding == null) {
            return Initial.TRUSTED;   // in no open boundary's membership: created after every one of them
        }
        UUID boundaryId = uuid(holding.get("id"));
        String source = String.valueOf(holding.get("source"));
        meters.counter("pointsman.budget.recovery.held", "source", source.toLowerCase(java.util.Locale.ROOT)).increment();
        log.error("budget recovery: tag {} has no trust row and {} ({} {}); it starts RECOVERING and refuses 503 "
                + "budget_recovering until its balance is attested", tag, why, source, boundaryId);
        return new Initial("RECOVERING", boundaryId);
    }

    /**
     * Once per counter-store run id: is a recently ACTIVE tag's epoch missing? Then record a COUNTER_STORE_LOSS
     * boundary. No counter store configured: nothing is fenced, nothing to check. Not yet installed: the one-time
     * installation adopts what exists, and nothing has been activated to lose.
     */
    void checkCounterStore() {
        RedisScriptExecutor executor = redis == null ? null : redis.getIfAvailable();
        if (executor == null) {
            return;
        }
        String runId = String.valueOf(executor.serverRunId());
        if (runId.equals(checkedRunId.get())) {
            return;
        }
        Integer installed = jdbc.queryForObject("select count(*) from budget_fence_install", Integer.class);
        if (installed != null && installed > 0) {
            List<String> active = jdbc.queryForList("select tag from budget_trust where state = 'TRUSTED' and "
                    + "activation_state = 'ACTIVE' order by updated_at desc limit " + LOSS_SAMPLE, String.class);
            for (String tag : active) {
                if (!executor.hasKey(LimitRuleEngine.epochKey(tag))) {
                    log.error("budget recovery: tag {} is durably ACTIVE but its epoch is missing from the counter "
                            + "store (run id {}): the counter store lost data", tag, runId);
                    record(Source.COUNTER_STORE_LOSS, runId);
                    break;
                }
            }
        }
        checkedRunId.set(runId);
    }

    /**
     * Record a boundary once per (source, ref); a repeat is a no-op that returns the existing boundary (open or, for a
     * counter-store loss, closed). The boundary and its MEMBERSHIP - every scope that exists now - commit together.
     */
    public UUID record(Source source, String sourceRef) {
        List<UUID> existing = jdbc.queryForList("select id from budget_recovery_boundary where source = ? and "
                + "source_ref = ?", UUID.class, source.name(), sourceRef);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(clock.instant());
        int[] counts;
        try {
            counts = tx.execute(status -> {
                jdbc.update("insert into budget_recovery_boundary (id, source, source_ref, boundary_at, recorded_at, "
                        + "membership_recorded) values (?, ?, ?, ?, ?, true)", id, source.name(), sourceRef, now, now);
                int members = jdbc.update("insert into budget_recovery_scope (boundary_id, scope_id) select ?, id from scopes",
                        id);
                // Step 3, B2 (recovery contract 1.4): under a DECLARED restore a TRUSTED row is no proof of a complete
                // balance - a retained counter misses deferred positive adjustments (D-2), and a lost OWED adjustment
                // leaves no evidence at all - so every trusted tag is held until its balance is attested. Same
                // transaction as the boundary: a restart with the same id finds the boundary and fences nothing again.
                int fenced = source == Source.DECLARED_RESTORE
                        ? jdbc.update("update budget_trust set state = 'FENCED', fence_reason = 'declared_restore', "
                                + "updated_at = current_timestamp where state = 'TRUSTED'")
                        : 0;
                return new int[] {members, fenced};
            });
        } catch (org.springframework.dao.DuplicateKeyException racedByAnotherInstance) {
            return jdbc.queryForObject("select id from budget_recovery_boundary where source = ? and source_ref = ?",
                    UUID.class, source.name(), sourceRef);
        }
        meters.counter("pointsman.budget.recovery.boundary", "source", source.name().toLowerCase(java.util.Locale.ROOT))
                .increment();
        if (counts[1] > 0) {
            meters.counter("pointsman.budget.fenced", "reason", BudgetTrustStore.FenceReason.DECLARED_RESTORE.wire())
                    .increment(counts[1]);
        }
        log.error("budget recovery boundary {} recorded ({} {}) with {} member scope(s) and {} trusted tag(s) fenced: "
                + "tags first seen without a trust row start RECOVERING, fenced tags refuse, until each is attested",
                id, source, sourceRef, counts[0], counts[1]);
        return id;
    }

    public List<Boundary> list() {
        return jdbc.query("select b.id, b.source, b.source_ref, b.boundary_at, b.recorded_at, b.closed_at, b.closed_by, "
                        + "b.closed_reason, b.membership_recorded, (select count(*) from budget_recovery_scope m "
                        + "where m.boundary_id = b.id) from budget_recovery_boundary b order by b.recorded_at desc",
                (rs, i) -> new Boundary(uuid(rs.getObject(1)), rs.getString(2), rs.getString(3),
                        instant(rs.getTimestamp(4)), instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6)),
                        rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getLong(10)));
    }

    /** Close an open COUNTER_STORE_LOSS boundary. It stops holding tags first seen later; tags it already held stay
     *  held. A DECLARED_RESTORE boundary is refused (see the class comment). */
    public Optional<Boundary> close(UUID id, String by, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason is required: closing a boundary asserts something about the "
                    + "database (for example that it was not restored)");
        }
        List<String> source = jdbc.queryForList("select source from budget_recovery_boundary where id = ?", String.class, id);
        if (!source.isEmpty() && Source.DECLARED_RESTORE.name().equals(source.get(0))) {
            throw new IllegalStateException("a DECLARED_RESTORE boundary cannot be closed: its members not yet seen would "
                    + "be trusted at zero on their first request; each is resolved by attestation when first seen");
        }
        int closed = jdbc.update("update budget_recovery_boundary set closed_at = ?, closed_by = ?, closed_reason = ? "
                + "where id = ? and closed_at is null", Timestamp.from(clock.instant()), by, reason, id);
        Optional<Boundary> now = list().stream().filter(b -> b.id().equals(id)).findFirst();
        if (closed == 0 && now.isPresent()) {
            throw new IllegalStateException("boundary " + id + " is already closed");
        }
        return now;   // empty: no such boundary
    }

    private static UUID scopeOf(String tag) {
        try {
            return UUID.fromString(tag);
        } catch (IllegalArgumentException notAScope) {
            return null;   // the platform tag, or anything that is not a scope id
        }
    }

    private static UUID uuid(Object value) {
        return value == null ? null : value instanceof UUID u ? u : UUID.fromString(value.toString());
    }

    private static Instant instant(Object value) {
        return value instanceof Timestamp ts ? ts.toInstant()
                : value instanceof java.time.OffsetDateTime odt ? odt.toInstant()
                : value instanceof Instant i ? i : null;
    }
}
