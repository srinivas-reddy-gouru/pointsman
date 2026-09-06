package dev.pointsman.gateway.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * One instance runs a scheduled job that writes shared rows; the others stand down (multi-instance
 * slice C, finding M-4).
 *
 * <h2>Which jobs, and why only those</h2>
 * Of the five {@code @Scheduled} methods, three are correctly per-instance and must NOT take this
 * lock: {@code RegistryReconciler} and {@code ControlReconciler} each compare their OWN in-memory
 * snapshot version against the shared row, and {@code BanditParametersRegistry.poll} refreshes its
 * OWN posterior snapshot - duplicating those is the point of them. The two that write shared rows
 * are {@code RetentionService.nightly} (N concurrent batched-delete loops contending for row locks
 * on {@code usage_events}, the largest and most billing-critical table, and N-fold inflation of
 * {@code gateway.retention.purged_rows}) and {@code BudgetRollupService.scheduledRebuild} (a DELETE
 * plus batch INSERT of the same composite-PK rows every sixty seconds, whose visible symptom is a
 * recurring warning on N-1 instances). Both converge, so this is contention and unreadable metrics
 * rather than corruption - which is why a lock, not a redesign.
 *
 * <h2>Postgres advisory lock, not Redis SET NX PX - the death question decides it</h2>
 * The counter endpoint is already a hard dependency, so Redis was the obvious alternative. What
 * separates them is what happens when the instance holding the lock dies mid-job. A Redis lock is
 * held by an EXPIRY that has to be guessed in advance: set it shorter than the job's worst case and
 * it lapses while the job is still running, so a second instance starts the very concurrent purge
 * the lock exists to prevent; set it longer and a crashed instance blocks the job for that long -
 * for a nightly purge, potentially skipping a night. A Postgres advisory lock is held by the
 * SESSION: when the instance dies, its TCP connection drops, Postgres reaps the backend and the
 * lock is released immediately, with no duration to guess and no window in which two instances hold
 * it. The lock also lives in the same database as the rows it protects, so it shares their failure
 * domain: if Postgres is unreachable the job could not run anyway.
 *
 * <p>The lock is taken on a DEDICATED connection held for the job's duration and released in a
 * finally, because an advisory lock belongs to the session and a pooled connection returned mid-job
 * would carry it away. Closing the connection releases it even if the unlock statement fails.
 *
 * <h2>What a losing instance does</h2>
 * It COUNTS, and logs at debug. The counter is the operator's answer:
 * {@code gateway.scheduled_job.skipped{job=...,reason=held-elsewhere}} rising by roughly (N-1) per
 * run is a working lock, and a flat counter with no runs is a broken scheduler - a distinction a
 * silent skip cannot make. {@code reason=no-connection} is a database problem wearing a lock's
 * clothes, and is deliberately a different series.
 * A log line on N-1 instances every night is noise that would teach operators to filter the very
 * message that matters, so the log stays at debug and the metric carries the signal.
 *
 * <h2>Other engines</h2>
 * The advisory-lock functions are Postgres-only. When the statement fails (H2 in unit fixtures, or
 * any non-Postgres engine), the body RUNS: a single-instance deployment is the only place that
 * happens, and refusing to purge there would be a worse failure than the contention this prevents.
 */
@Component
public class SharedJobLock {

    private static final Logger log = LoggerFactory.getLogger(SharedJobLock.class);

    private final DataSource dataSource;
    private final MeterRegistry meters;
    private volatile boolean unsupportedLogged;

    public SharedJobLock(DataSource dataSource, MeterRegistry meters) {
        this.dataSource = dataSource;
        this.meters = meters;
    }

    /**
     * Run {@code body} on exactly one instance. Returns true when this instance ran it, false when
     * another instance holds the lock (counted, debug-logged, never an error).
     */
    public boolean runExclusively(String job, Runnable body) {
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException | RuntimeException noConnection) {
            // NOT the same as "this engine has no advisory locks". No connection means the database
            // is unreachable or the pool is exhausted, and both of these jobs write to that same
            // database - so running the body unguarded would neither work nor be safe. Counted as a
            // skip, because it IS one, and the next tick or the next night retries.
            skipped(job, "no-connection").increment();
            log.debug("scheduled job {} skipped: no database connection for the lock ({})",
                    job, noConnection.toString());
            return false;
        }
        boolean held;
        try {
            held = tryLock(connection, lockKey(job));
        } catch (SQLException | RuntimeException unsupported) {
            // The connection works but the statement does not: a non-Postgres engine (H2 in unit
            // fixtures). Single instance is the only place that happens, and refusing to purge
            // there would be a worse failure than the contention this prevents.
            close(connection);
            if (!unsupportedLogged) {
                unsupportedLogged = true;
                log.debug("advisory locks unsupported by this engine ({}) - scheduled jobs run "
                        + "unguarded, which is correct on a single instance", unsupported.toString());
            }
            body.run();
            return true;
        }
        if (!held) {
            skipped(job, "held-elsewhere").increment();
            log.debug("scheduled job {} skipped: another instance holds the lock", job);
            close(connection);
            return false;
        }
        try {
            body.run();
            return true;
        } finally {
            unlock(connection, lockKey(job));
            close(connection);
        }
    }

    private Counter skipped(String job, String reason) {
        return Counter.builder("gateway.scheduled_job.skipped")
                .tag("job", job)
                .tag("reason", reason)
                .description("scheduled runs this instance did not perform (M-4). reason=held-elsewhere "
                        + "rising by roughly (N-1) per run is a working lock; a flat counter with no runs "
                        + "is a broken scheduler; reason=no-connection is a database problem, not a lock one")
                .register(meters);
    }

    private static boolean tryLock(Connection connection, long key) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("select pg_try_advisory_lock(?)")) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection connection, long key) {
        try (PreparedStatement ps = connection.prepareStatement("select pg_advisory_unlock(?)")) {
            ps.setLong(1, key);
            ps.execute();
        } catch (SQLException e) {
            // Closing the connection releases it anyway - the session IS the lease.
            log.debug("advisory unlock failed; the connection close releases it: {}", e.toString());
        }
    }

    private static void close(Connection connection) {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // nothing to do; the backend is reaped when the socket drops
            }
        }
    }

    /** A stable 64-bit key per job name - Postgres advisory locks are keyed by number, not string. */
    public static long lockKey(String job) {
        CRC32 crc = new CRC32();
        crc.update(("pointsman/scheduled/" + job).getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }
}
