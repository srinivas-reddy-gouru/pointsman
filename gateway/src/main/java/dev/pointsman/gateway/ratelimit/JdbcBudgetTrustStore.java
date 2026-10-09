package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link BudgetTrustStore} on PostgreSQL ({@code budget_trust}, {@code budget_counter_init}; V54 and V55).
 *
 * <h2>What is cached, and what never is</h2>
 * Trust is cached per instance only for a generation this instance read as TRUSTED and ACTIVE. Any fence, generation
 * change or attestation drops it ({@link #invalidate}). {@link #read} is never cached: activation decisions always act
 * on the durable row. A FENCED or RECOVERING tag is re-read at most once per second, so a refused tag does not query the
 * database on every request, and an attestation reopens it promptly.
 *
 * <h2>Failure posture</h2>
 * A database failure propagates. The engine's catch turns it into a store error, and the budget gate then fails closed
 * through the ledger oracle, exactly as for an unreachable counter store.
 */
@Component
public class JdbcBudgetTrustStore implements BudgetTrustStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcBudgetTrustStore.class);
    static final long UNTRUSTED_RECHECK_MILLIS = 1_000;

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final Clock clock;
    private final org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks;
    private final BudgetRecoveryBoundary boundary;
    private final ConcurrentHashMap<String, Trust> trusted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> untrustedUntil = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public JdbcBudgetTrustStore(JdbcTemplate jdbc, MeterRegistry meters,
                                org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks,
                                BudgetRecoveryBoundary boundary) {
        this(jdbc, meters, Clock.systemUTC(), storeChecks, boundary);
    }

    /** Without a recovery boundary: a first-sight tag always starts TRUSTED (the pre-batch-45 behaviour). Tests only. */
    JdbcBudgetTrustStore(JdbcTemplate jdbc, MeterRegistry meters, Clock clock,
                         org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks) {
        this(jdbc, meters, clock, storeChecks, null);
    }

    JdbcBudgetTrustStore(JdbcTemplate jdbc, MeterRegistry meters, Clock clock,
                         org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks,
                         BudgetRecoveryBoundary boundary) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.clock = clock;
        this.storeChecks = storeChecks;
        this.boundary = boundary;
    }

    @Override
    public Optional<Trust> trusted(String tag) {
        BudgetStoreChecks checks = storeChecks == null ? null : storeChecks.getIfAvailable();
        if (checks != null && checks.enforcing()) {
            // store-checks=enforce and a check fails: an in-process restore or eviction would go undetected, so no
            // balance on this store is believed until the checks pass again.
            return Optional.empty();
        }
        Trust cached = trusted.get(tag);
        if (cached != null) {
            return Optional.of(cached);
        }
        Long until = untrustedUntil.get(tag);
        if (until != null && until > clock.millis()) {
            return Optional.empty();
        }
        Map<String, Object> row = row(tag);
        String state = (String) row.get("state");
        if (!"TRUSTED".equals(state)) {
            untrustedUntil.put(tag, clock.millis() + UNTRUSTED_RECHECK_MILLIS);
            return Optional.empty();
        }
        if (!"ACTIVE".equals(row.get("activation_state"))) {
            return Optional.empty();   // trusted but not yet activated: the activator decides, never the cache
        }
        long generation = ((Number) row.get("generation")).longValue();
        Map<String, Long> inits = new HashMap<>();
        if (generation > 1) {
            jdbc.query("select counter_key, initial_micros from budget_counter_init where tag = ? and generation = ?",
                    rs -> {
                        inits.put(rs.getString(1), rs.getLong(2));
                    }, tag, generation);
        }
        Trust trust = new Trust(generation, Map.copyOf(inits), millis(row.get("trusted_at"), Long.MAX_VALUE));
        trusted.put(tag, trust);
        untrustedUntil.remove(tag);
        return Optional.of(trust);
    }

    @Override
    public State read(String tag) {
        Map<String, Object> row = row(tag);
        Object id = row.get("activation_id");
        return new State(((Number) row.get("generation")).longValue(), (String) row.get("state"),
                Activation.valueOf((String) row.get("activation_state")),
                id == null ? null : id instanceof UUID u ? u : UUID.fromString(id.toString()),
                millis(row.get("activation_started_at"), 0L));
    }

    @Override
    public Optional<Claim> claimActivation(String tag, long generation, long leaseMillis) {
        UUID id = UUID.randomUUID();
        Timestamp leaseExpiredBefore = new Timestamp(clock.millis() - leaseMillis);
        int claimed = jdbc.update("update budget_trust set activation_state = 'ACTIVATING', activation_id = ?, "
                + "activation_seq = activation_seq + 1, "
                + "activation_started_at = current_timestamp, updated_at = current_timestamp "
                + "where tag = ? and generation = ? and state = 'TRUSTED' and (activation_state = 'NONE' "
                + "or (activation_state = 'ACTIVATING' and activation_started_at < ?))",
                id, tag, generation, leaseExpiredBefore);
        if (claimed != 1) {
            return Optional.empty();
        }
        // The seq this claim's own compare-and-set produced, read by the claim's id: if a later claim has already
        // replaced ours, the row no longer carries our id and there is no seq to act on.
        List<Long> seq = jdbc.queryForList("select activation_seq from budget_trust where tag = ? and activation_id = ?",
                Long.class, tag, id);
        return seq.isEmpty() ? Optional.empty() : Optional.of(new Claim(id, seq.get(0)));
    }

    @Override
    public boolean acknowledgeActivation(String tag, long generation, UUID activationId) {
        int acknowledged = jdbc.update("update budget_trust set activation_state = 'ACTIVE', updated_at = current_timestamp "
                + "where tag = ? and generation = ? and activation_id = ? and activation_state = 'ACTIVATING'",
                tag, generation, activationId);
        invalidate(tag);
        return acknowledged == 1;
    }

    @Override
    public void fence(String tag, long generation, FenceReason reason) {
        invalidate(tag);
        int changed = jdbc.update("update budget_trust set state = 'FENCED', fence_reason = ?, updated_at = current_timestamp "
                + "where tag = ? and generation = ? and state = 'TRUSTED'", reason.wire(), tag, generation);
        untrustedUntil.put(tag, clock.millis() + UNTRUSTED_RECHECK_MILLIS);
        meters.counter("pointsman.budget.fenced", "reason", reason.wire()).increment();
        if (changed > 0) {
            log.error("Budget FENCED for tag {} generation {} ({}): budgeted requests on this tag refuse 503 "
                    + "budget_recovering until its balance is recovered or attested.", tag, generation, reason.wire());
        }
    }

    @Override
    public void invalidate(String tag) {
        trusted.remove(tag);
        untrustedUntil.remove(tag);
    }

    /** Record generation 1 as trusted, activation NONE, for a tag with no row; a racing replica's insert wins and this
     *  one is a no-op. A plain insert and the duplicate-key outcome rather than ON CONFLICT, for every engine in use. */
    static void insertGenerationOne(JdbcTemplate jdbc, String tag) {
        insertGenerationOne(jdbc, tag, BudgetRecoveryBoundary.Initial.TRUSTED);
    }

    /** Generation 1 in the state the recovery boundary decided: TRUSTED (trusted now) or RECOVERING (attest to open,
     *  linked to its boundary through recovery_id). A racing replica decides from the same durable inputs. */
    static void insertGenerationOne(JdbcTemplate jdbc, String tag, BudgetRecoveryBoundary.Initial initial) {
        try {
            if (initial.held()) {
                jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, recovery_id, trusted_at, "
                        + "activation_state, activation_seq, fence_reason, updated_at) values (?, 1, 'RECOVERING', 0, ?, null, "
                        + "'NONE', 0, 'recovery_boundary', current_timestamp)", tag, initial.boundaryId());
            } else {
                jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at, "
                        + "activation_state, activation_seq, updated_at) values (?, 1, 'TRUSTED', 0, current_timestamp, "
                        + "'NONE', 0, current_timestamp)", tag);
            }
        } catch (org.springframework.dao.DuplicateKeyException alreadyRecorded) {
            // another instance recorded it first: the same generation, nothing to do
        }
    }

    private Map<String, Object> row(String tag) {
        List<Map<String, Object>> rows = select(tag);
        if (rows.isEmpty()) {
            // First sight of this tag. On an intact database it has no cost counter anywhere and starts TRUSTED; after
            // a recorded restore or counter-store loss, a tag that predates the boundary may hide lost spend and starts
            // RECOVERING instead (BudgetRecoveryBoundary is the one place that decides).
            insertGenerationOne(jdbc, tag, boundary == null ? BudgetRecoveryBoundary.Initial.TRUSTED
                    : boundary.initialState(tag));
            rows = select(tag);
        }
        return rows.get(0);
    }

    private List<Map<String, Object>> select(String tag) {
        return jdbc.queryForList("select generation, state, trusted_at, activation_state, activation_id, "
                + "activation_started_at from budget_trust where tag = ?", tag);
    }

    /** A timestamptz as returned by either JDBC mapping in use (Timestamp from a plain driver, OffsetDateTime from the
     *  application's): one conversion, shared by the trust store and the evidence report. */
    static long millis(Object value, long otherwise) {
        return value instanceof Timestamp ts ? ts.getTime()
                : value instanceof java.time.OffsetDateTime odt ? odt.toInstant().toEpochMilli()
                : otherwise;
    }
}
