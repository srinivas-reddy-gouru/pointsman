package dev.pointsman.gateway.quality.auxiliary;

import dev.pointsman.gateway.quality.QualityProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Admission and settlement for operator-funded auxiliary attempts.
 *
 * <h2>Fleet-wide by construction</h2>
 * {@link #reserve} is ONE conditional UPDATE on the account row: it increments calls, reservation and in-flight only
 * if, after the increment, calls, spend (spent + reserved + unknown), concurrency and unknown exposure all stay within
 * their limits. Two replicas racing for the last unit cannot both win, because the database applies the condition
 * and the increment atomically. Nothing is held per process, so a restart cannot reset an allowance.
 *
 * <h2>Settlement never under-counts</h2>
 * <ul>
 *   <li>observed cost: the reservation is released and the actual cost spent;</li>
 *   <li>unobserved after a send that may have executed (timeout, interrupted stream, crash): the reservation moves to
 *       UNKNOWN exposure - never refunded, never zero - until an operator reconciles it;</li>
 *   <li>proven never sent: released.</li>
 * </ul>
 * Settlement is idempotent: only a RESERVED attempt can settle, so a duplicate or racing settle changes nothing.
 * Unsettled reservations past their deadline are expired to UNKNOWN by {@link #expireStale}.
 *
 * <p>No tenant budget, usage ledger or invoice is touched.
 */
public class QualityAuxLedger implements AuxAllowance {

    public sealed interface Result permits Admitted, Refused {
    }

    public record Admitted(UUID attemptId, long reservedMicros) implements Result {
    }

    /** {@code reason}: aux_disabled, call_limit, spend_limit, concurrency_limit, unknown_exposure_limit. */
    public record Refused(String reason) implements Result {
    }

    public record Snapshot(String accountId, long callsUsed, long spentMicros, long reservedMicros, long unknownMicros,
                           int inFlight, QualityProperties.Aux limits, boolean fenced, String fenceReason) {
        public Snapshot(String accountId, long callsUsed, long spentMicros, long reservedMicros, long unknownMicros,
                        int inFlight, QualityProperties.Aux limits) {
            this(accountId, callsUsed, spentMicros, reservedMicros, unknownMicros, inFlight, limits, false, null);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final QualityProperties.Aux aux;
    private final MeterRegistry meters;
    private final Supplier<Instant> clock;

    public QualityAuxLedger(JdbcTemplate jdbc, TransactionTemplate tx, QualityProperties props, MeterRegistry meters,
                            Supplier<Instant> clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.aux = props.aux();
        this.meters = meters;
        this.clock = clock;
    }

    /** Creates the account row once; a second instance's attempt is a no-op. */
    public void ensureAccount() {
        if (!aux.enabled()) {
            return;
        }
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM quality_aux_accounts WHERE account_id = ?",
                Integer.class, aux.accountId());
        if (exists != null && exists > 0) {
            return;
        }
        try {
            jdbc.update("INSERT INTO quality_aux_accounts (account_id, calls_used, spent_micros, reserved_micros, "
                    + "unknown_micros, in_flight, updated_at) VALUES (?, 0, 0, 0, 0, 0, ?)", aux.accountId(), ts(clock.get()));
        } catch (DuplicateKeyException raced) {
            // another instance created it first: the row exists, which is all this method promises
        }
    }

    /** TEST SEAM (review 13, D1): runs inside admission after the account row was mutated and before the attempt is
     *  completely persisted; a throw there is a fault injected at the worst point. No-op in production. */
    private volatile Runnable admissionProbe = () -> { };

    public void setAdmissionProbe(Runnable probe) {
        this.admissionProbe = probe == null ? () -> { } : probe;
    }

    /**
     * The admission could not be shown to have rolled back: the failure surfaced while COMMITTING, so the reservation
     * may or may not exist. The caller must not dispatch and cannot settle it (it has no attempt id); if it did commit,
     * the reservation expires to UNKNOWN exposure - conservative, never a silent zero.
     */
    public static final class UncertainAdmissionException extends RuntimeException {
        public UncertainAdmissionException(Throwable cause) {
            super("auxiliary admission outcome uncertain (failure at commit)", cause);
        }
    }

    /**
     * The production path for every quoted attempt (review 13, D1): the account mutation, the attempt row AND its
     * pricing identity are one INSERT inside one transaction, and Admitted is returned only after it commits. A
     * failure inside the transaction rolls the whole admission back and is answered as a refusal
     * ({@code admission_rolled_back}) - nothing was reserved, so nothing may be sent.
     */
    @Override
    public Result reserve(QualityAuxAttempt.Kind kind, String correlation, AuxBounds.Quote quote) {
        return admit(kind, correlation, quote == null ? null : quote.boundMicros(), quote);
    }

    /** Bound-only admission (no pricing identity): fixtures and pre-C5 callers. Same single transaction. */
    @Override
    public Result reserve(QualityAuxAttempt.Kind kind, String correlation, Long boundMicros) {
        return admit(kind, correlation, boundMicros, null);
    }

    private Result admit(QualityAuxAttempt.Kind kind, String correlation, Long boundMicros, AuxBounds.Quote quote) {
        if (!aux.enabled()) {
            return refused("aux_disabled");
        }
        if (boundMicros == null || boundMicros < 0) {
            return refused("unbounded");
        }
        if (boundMicros > aux.maxAttemptMicros()) {
            return refused("attempt_over_ceiling");
        }
        long r = boundMicros;
        Instant now = clock.get();
        java.util.concurrent.atomic.AtomicBoolean callbackDone = new java.util.concurrent.atomic.AtomicBoolean();
        Result result;
        try {
            result = tx.execute(status -> {
            int updated = jdbc.update("UPDATE quality_aux_accounts SET calls_used = calls_used + 1, "
                            + "reserved_micros = reserved_micros + ?, in_flight = in_flight + 1, updated_at = ? "
                            + "WHERE account_id = ? AND calls_used < ? "
                            + "AND spent_micros + reserved_micros + unknown_micros + ? <= ? "
                            + "AND in_flight < ? AND unknown_micros <= ? AND fenced_at IS NULL",
                    r, ts(now), aux.accountId(), aux.maxCalls(), r, aux.maxSpendMicros(), aux.maxConcurrent(),
                    aux.maxUnknownMicros());
            if (updated != 1) {
                callbackDone.set(true);
                return new Refused(whyRefused(r));
            }
            admissionProbe.run();
            UUID id = UUID.randomUUID();
            jdbc.update("INSERT INTO quality_aux_attempts (id, account_id, kind, correlation, state, reserved_micros, "
                            + "created_at, deadline_at, priced_model, input_per_1k, output_per_1k) "
                            + "VALUES (?, ?, ?, ?, 'RESERVED', ?, ?, ?, ?, ?, ?)",
                    id, aux.accountId(), kind.name(), bounded(correlation), r, ts(now),
                    ts(now.plusMillis(aux.reservationTimeoutMs())), quote == null ? null : quote.model(),
                    quote == null ? null : quote.inputPer1k(), quote == null ? null : quote.outputPer1k());
            callbackDone.set(true);
            return new Admitted(id, r);
        });
        } catch (RuntimeException failure) {
            if (callbackDone.get()) {
                // the work completed and the COMMIT failed: whether it took effect is unknown
                throw new UncertainAdmissionException(failure);
            }
            // thrown inside the transaction: rolled back as a whole - nothing reserved
            meters.counter("pointsman.quality.aux.refused", "reason", "admission_rolled_back").increment();
            return new Refused("admission_rolled_back");
        }
        if (result instanceof Refused refusal) {
            meters.counter("pointsman.quality.aux.refused", "reason", refusal.reason()).increment();
        } else {
            meters.counter("pointsman.quality.aux.reserved", "kind", kind.name().toLowerCase(java.util.Locale.ROOT)).increment();
        }
        return result;
    }

    /**
     * Settle one attempt. {@code actualMicros} non-null = observed cost. Null with {@code possiblySent} = the cost may
     * exist and was not observed: UNKNOWN exposure. Null without = proven never sent: released. Returns false when the
     * attempt was not RESERVED (already settled): idempotent.
     */
    @Override
    public boolean settle(UUID attemptId, Long actualMicros, boolean possiblySent, String note) {
        if (actualMicros != null && actualMicros < 0) {
            throw new IllegalArgumentException("actual cost cannot be negative");
        }
        Instant now = clock.get();
        Boolean done = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT account_id, reserved_micros FROM quality_aux_attempts WHERE id = ? AND state = 'RESERVED'", attemptId);
            if (rows.isEmpty()) {
                return false;
            }
            long r = ((Number) rows.get(0).get("reserved_micros")).longValue();
            String account = (String) rows.get(0).get("account_id");
            String state = actualMicros != null ? "SETTLED" : possiblySent ? "UNKNOWN" : "RELEASED";
            int claimed = jdbc.update("UPDATE quality_aux_attempts SET state = ?, actual_micros = ?, settled_at = ?, "
                    + "note = ? WHERE id = ? AND state = 'RESERVED'", state, actualMicros, ts(now), bounded(note), attemptId);
            if (claimed != 1) {
                return false;   // a racing settle won
            }
            if (actualMicros != null) {
                // The OBSERVED cost is what was spent, even above the admitted bound: it is recorded, never clipped. An
                // overrun means the bound was wrong for this provider, so the account is FENCED - no further attempt
                // is admitted until an operator has looked (unfence).
                jdbc.update("UPDATE quality_aux_accounts SET reserved_micros = reserved_micros - ?, spent_micros = "
                        + "spent_micros + ?, in_flight = in_flight - 1, updated_at = ? WHERE account_id = ?",
                        r, actualMicros, ts(now), account);
                fenceIfOverrun(attemptId, account, actualMicros, r, note, now);
            } else if (possiblySent) {
                jdbc.update("UPDATE quality_aux_accounts SET reserved_micros = reserved_micros - ?, unknown_micros = "
                        + "unknown_micros + ?, in_flight = in_flight - 1, updated_at = ? WHERE account_id = ?",
                        r, r, ts(now), account);
            } else {
                jdbc.update("UPDATE quality_aux_accounts SET reserved_micros = reserved_micros - ?, in_flight = "
                        + "in_flight - 1, updated_at = ? WHERE account_id = ?", r, ts(now), account);
            }
            return true;
        });
        if (Boolean.TRUE.equals(done)) {
            meters.counter("pointsman.quality.aux.settled", "state",
                    actualMicros != null ? "settled" : possiblySent ? "unknown" : "released").increment();
        }
        return Boolean.TRUE.equals(done);
    }

    /**
     * THE overrun rule, for every path that turns exposure into observed spend (settlement and reconciliation): an
     * actual cost above the admitted bound is recorded on the attempt and fences the account in the caller's
     * transaction. The actual cost itself is never clipped (the caller has already added it to spent).
     */
    private void fenceIfOverrun(UUID attemptId, String account, long actualMicros, long admitted, String note, Instant now) {
        if (actualMicros <= admitted) {
            return;
        }
        jdbc.update("UPDATE quality_aux_attempts SET note = ? WHERE id = ?",
                bounded("overrun: actual " + actualMicros + " > admitted bound " + admitted
                        + (note == null ? "" : "; " + note)), attemptId);
        jdbc.update("UPDATE quality_aux_accounts SET fenced_at = ?, fence_reason = ? WHERE account_id = ? "
                        + "AND fenced_at IS NULL", ts(now),
                bounded("attempt " + attemptId + " cost " + actualMicros + " above its admitted bound " + admitted),
                account);
        meters.counter("pointsman.quality.aux.overrun").increment();
    }

    /** Clears an overrun fence after an operator has reviewed it; the overrun itself stays recorded as spent. */
    public boolean unfence(String actor, String reason) {
        return jdbc.update("UPDATE quality_aux_accounts SET fenced_at = NULL, fence_reason = ?, updated_at = ? "
                        + "WHERE account_id = ? AND fenced_at IS NOT NULL",
                bounded("cleared by " + actor + ": " + reason), ts(clock.get()), aux.accountId()) == 1;
    }

    /** Reservations past their deadline become UNKNOWN exposure (conservative: they may have executed). */
    public int expireStale() {
        List<UUID> stale = jdbc.queryForList("SELECT id FROM quality_aux_attempts WHERE state = 'RESERVED' "
                + "AND deadline_at < ?", UUID.class, ts(clock.get()));
        int n = 0;
        for (UUID id : stale) {
            if (settle(id, null, true, "expired_unsettled")) {
                n++;
            }
        }
        return n;
    }

    /** Operator reconciliation of an UNKNOWN attempt with a reviewed actual cost. */
    public boolean reconcile(UUID attemptId, long actualMicros, String note) {
        if (actualMicros < 0) {
            throw new IllegalArgumentException("actual cost cannot be negative");
        }
        Instant now = clock.get();
        Boolean done = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT account_id, reserved_micros FROM quality_aux_attempts WHERE id = ? AND state = 'UNKNOWN'", attemptId);
            if (rows.isEmpty()) {
                return false;
            }
            long r = ((Number) rows.get(0).get("reserved_micros")).longValue();
            String account = (String) rows.get(0).get("account_id");
            if (jdbc.update("UPDATE quality_aux_attempts SET state = 'SETTLED', actual_micros = ?, settled_at = ?, note = ? "
                    + "WHERE id = ? AND state = 'UNKNOWN'", actualMicros, ts(now), bounded(note), attemptId) != 1) {
                return false;
            }
            jdbc.update("UPDATE quality_aux_accounts SET unknown_micros = unknown_micros - ?, spent_micros = spent_micros "
                    + "+ ?, updated_at = ? WHERE account_id = ?", r, actualMicros, ts(now), account);
            // C2: a late observation that disproves the bound fences exactly as a direct settlement does, in the same
            // transaction as the spend it records (the conditional state update above makes a racing duplicate a no-op).
            fenceIfOverrun(attemptId, account, actualMicros, r, note, now);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    public Snapshot snapshot() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM quality_aux_accounts WHERE account_id = ?",
                aux.accountId());
        if (rows.isEmpty()) {
            return new Snapshot(aux.accountId(), 0, 0, 0, 0, 0, aux);
        }
        Map<String, Object> r = rows.get(0);
        return new Snapshot(aux.accountId(), num(r, "calls_used"), num(r, "spent_micros"), num(r, "reserved_micros"),
                num(r, "unknown_micros"), (int) num(r, "in_flight"), aux, r.get("fenced_at") != null || r.get("FENCED_AT") != null,
                (String) (r.get("fence_reason") != null ? r.get("fence_reason") : r.get("FENCE_REASON")));
    }

    private String whyRefused(long r) {
        Snapshot s = snapshot();
        if (s.fenced()) return "fenced_after_overrun";
        if (s.callsUsed() >= aux.maxCalls()) return "call_limit";
        if (s.unknownMicros() > aux.maxUnknownMicros()) return "unknown_exposure_limit";
        if (s.inFlight() >= aux.maxConcurrent()) return "concurrency_limit";
        if (s.spentMicros() + s.reservedMicros() + s.unknownMicros() + r > aux.maxSpendMicros()) return "spend_limit";
        return "account_missing";
    }

    private Refused refused(String reason) {
        meters.counter("pointsman.quality.aux.refused", "reason", reason).increment();
        return new Refused(reason);
    }

    private static long num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) v = row.get(key.toUpperCase(java.util.Locale.ROOT));
        return v == null ? 0 : ((Number) v).longValue();
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private static String bounded(String s) {
        return s == null ? null : s.length() <= 256 ? s : s.substring(0, 256);
    }
}
