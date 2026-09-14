package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link BudgetTrustStore} on PostgreSQL ({@code budget_trust}, {@code budget_counter_init}, V54).
 *
 * <h2>Read on the hot path, rarely</h2>
 * A trusted tag is cached per instance and read once; the cache is dropped for a tag the moment any script fences
 * it, so a fence is never masked by a stale trust. A fenced or recovering tag is re-read at most once per second, so
 * an attestation reopens it promptly without every refused request querying the database.
 *
 * <h2>Failure posture</h2>
 * A database failure propagates. The engine's catch turns it into a store error, and the budget gate then fails
 * closed through the ledger oracle exactly as for an unreachable counter store.
 */
@Component
public class JdbcBudgetTrustStore implements BudgetTrustStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcBudgetTrustStore.class);
    static final long UNTRUSTED_RECHECK_MILLIS = 1_000;

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final Clock clock;
    private final org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks;
    private final ConcurrentHashMap<String, Trust> trusted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> untrustedUntil = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public JdbcBudgetTrustStore(JdbcTemplate jdbc, MeterRegistry meters,
                                org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks) {
        this(jdbc, meters, Clock.systemUTC(), storeChecks);
    }

    JdbcBudgetTrustStore(JdbcTemplate jdbc, MeterRegistry meters, Clock clock,
                         org.springframework.beans.factory.ObjectProvider<BudgetStoreChecks> storeChecks) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.clock = clock;
        this.storeChecks = storeChecks;
    }

    @Override
    public Optional<Trust> trusted(String tag) {
        BudgetStoreChecks checks = storeChecks.getIfAvailable();
        if (checks != null && checks.enforcing()) {
            // store-checks=enforce and a check fails: an in-process restore or eviction would go undetected, so
            // no balance on this store is believed until the checks pass again.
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
        List<Map<String, Object>> rows = read(tag);
        if (rows.isEmpty()) {
            // Never trusted: a tag created after the fence was installed has no cost counter anywhere.
            insertGenerationOne(jdbc, tag);
            rows = read(tag);
        }
        Map<String, Object> row = rows.get(0);
        if (!"TRUSTED".equals(row.get("state"))) {
            untrustedUntil.put(tag, clock.millis() + UNTRUSTED_RECHECK_MILLIS);
            return Optional.empty();
        }
        long generation = ((Number) row.get("generation")).longValue();
        Object trustedAt = row.get("trusted_at");
        long trustedAtMillis = trustedAt instanceof java.sql.Timestamp ts ? ts.getTime()
                : trustedAt instanceof java.time.OffsetDateTime odt ? odt.toInstant().toEpochMilli()
                : Long.MAX_VALUE;   // unknown: no bucket is provably new, so only explicit balances start counters
        Map<String, Long> inits = new HashMap<>();
        if (generation > 1) {
            jdbc.query("select counter_key, initial_micros from budget_counter_init where tag = ? and generation = ?",
                    rs -> {
                        inits.put(rs.getString(1), rs.getLong(2));
                    }, tag, generation);
        }
        Trust trust = new Trust(generation, Map.copyOf(inits), trustedAtMillis);
        trusted.put(tag, trust);
        untrustedUntil.remove(tag);
        return Optional.of(trust);
    }

    @Override
    public boolean fenced(String tag, long generation, FenceReason reason) {
        trusted.remove(tag);
        if (reason == FenceReason.EPOCH_MISSING) {
            Integer notInstalled = jdbc.queryForObject("select count(*) from budget_trust where tag = ? and generation = ? "
                    + "and state = 'TRUSTED' and epoch_installed_at is null", Integer.class, tag, generation);
            if (notInstalled != null && notInstalled > 0) {
                return true;   // this generation's epoch was never written: install it, not a loss
            }
        }
        int changed = jdbc.update("update budget_trust set state = 'FENCED', updated_at = now() "
                + "where tag = ? and generation = ? and state = 'TRUSTED'", tag, generation);
        untrustedUntil.put(tag, clock.millis() + UNTRUSTED_RECHECK_MILLIS);
        meters.counter("pointsman.budget.fenced", "reason", reason.wire()).increment();
        if (changed > 0) {
            log.error("Budget FENCED for tag {} generation {} ({}): budgeted requests on this tag refuse 503 "
                    + "budget_recovering until its balance is recovered or attested.", tag, generation, reason.wire());
        }
        return false;
    }

    @Override
    public void epochInstalled(String tag, long generation) {
        jdbc.update("update budget_trust set epoch_installed_at = now(), updated_at = now() "
                + "where tag = ? and generation = ? and epoch_installed_at is null", tag, generation);
    }

    @Override
    public void invalidate(String tag) {
        trusted.remove(tag);
        untrustedUntil.remove(tag);
    }

    /** Record generation 1 as trusted for a tag with no row; a racing replica's insert wins and this one is a no-op.
     *  A plain insert and the duplicate-key outcome rather than ON CONFLICT, so it runs on every engine the suite uses. */
    static void insertGenerationOne(JdbcTemplate jdbc, String tag) {
        try {
            jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at, updated_at) "
                    + "values (?, 1, 'TRUSTED', 0, current_timestamp, current_timestamp)", tag);
        } catch (org.springframework.dao.DuplicateKeyException alreadyTrusted) {
            // another instance recorded it first: the same generation, nothing to do
        }
    }

    private List<Map<String, Object>> read(String tag) {
        return jdbc.queryForList("select generation, state, trusted_at from budget_trust where tag = ?", tag);
    }
}
