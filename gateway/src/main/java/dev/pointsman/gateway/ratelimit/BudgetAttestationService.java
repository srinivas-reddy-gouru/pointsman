package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * THE PHASE-1 WAY OUT OF A FENCE: an operator attests a tag's balances with an evidence reference (budget recovery
 * design section 7, phase 1; decision D6's audited endpoint). Until automatic recovery exists (phase 4) nothing else
 * reopens a fenced tag, so a fence is never lifted silently. An attestation names the generation
 * reviewed by the operator. A changed generation is refused under the trust-row lock; the operator must
 * review new evidence rather than retry a stale payload. This does not prove balance completeness,
 * or detect a database rollback that also rolls back the generation.
 *
 * <h2>Order, and why</h2>
 * One PostgreSQL transaction: lock the trust row, require it FENCED or RECOVERING, open generation + 1, write one
 * ATTESTED balance per counter, set TRUSTED with the epoch not yet installed, and audit - the audit row commits iff
 * the attestation does. Then, after commit, replace the Redis epoch with the new generation. A crash between the two
 * leaves PostgreSQL trusting a generation whose epoch is not written; the engine's first reservation sees the old
 * epoch's generation, and the replace is retried by re-running the attestation's second half on the next call
 * ({@link #activate}). It never re-grants: until the new epoch exists, reservations fence.
 */
@Service
public class BudgetAttestationService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AdminAuditor auditor;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final ObjectProvider<BudgetTrustStore> trustStores;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final ObjectProvider<BudgetEvidenceService> evidence;

    public BudgetAttestationService(JdbcTemplate jdbc, TransactionTemplate tx, AdminAuditor auditor,
                                    ObjectProvider<RedisScriptExecutor> redis,
                                    ObjectProvider<BudgetTrustStore> trustStores,
                                    io.micrometer.core.instrument.MeterRegistry meters,
                                    ObjectProvider<BudgetEvidenceService> evidence) {
        this.evidence = evidence;
        this.meters = meters;
        this.trustStores = trustStores;
        this.jdbc = jdbc;
        this.tx = tx;
        this.auditor = auditor;
        this.redis = redis;
    }

    public record TrustRow(String tag, long generation, String state, String activation, String fenceReason) { }

    /** The outcome of an operator fence: the generation now fenced, whether this call changed it (false = it was
     *  already not trusted: an idempotent repeat), and what the Redis half did (1 epoch inactive, 0 a newer
     *  generation's epoch left alone, -1 no epoch, null the counter store was not reachable). */
    public record Fenced(String tag, long generation, boolean changed, Long epoch) { }

    public record Attested(String tag, long generation, UUID recoveryId, int counters) { }

    /** Step 3, B3 (P4): an attested balance below what the gateway's own durable evidence proves the counter holds. */
    public static final class BelowEvidenceFloor extends IllegalStateException {
        BelowEvidenceFloor(String message) { super(message); }
    }

    public List<TrustRow> list() {
        return jdbc.query("select tag, generation, state, activation_state, fence_reason from budget_trust "
                        + "order by state <> 'FENCED', tag",
                (rs, i) -> new TrustRow(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5)));
    }

    public Attested attest(String tag, Long expectedGeneration, String evidenceRef, Map<String, Long> balances) {
        if (expectedGeneration == null || expectedGeneration < 1) {
            throw new IllegalArgumentException("expected_generation is required and must be positive: "
                    + "use the generation reviewed in the budget trust inventory");
        }
        if (evidenceRef == null || evidenceRef.isBlank()) {
            throw new IllegalArgumentException("evidence_ref is required: an attestation names what it rests on");
        }
        String prefix = "{" + tag + "}:" + LimitRuleEngine.KEY_PREFIX;
        for (Map.Entry<String, Long> balance : balances.entrySet()) {
            if (!balance.getKey().startsWith(prefix)) {
                throw new IllegalArgumentException("counter " + balance.getKey() + " is not a cost counter of tag " + tag);
            }
            if (balance.getValue() == null || balance.getValue() < 0) {
                throw new IllegalArgumentException("balance for " + balance.getKey() + " must be zero or more micros");
            }
        }
        UUID recoveryId = UUID.randomUUID();
        Attested attested = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "select generation, state, trusted_at from budget_trust where tag = ? for update", tag);
            if (rows.isEmpty()) {
                throw new java.util.NoSuchElementException("no budget trust for tag " + tag);
            }
            long currentGeneration = ((Number) rows.get(0).get("generation")).longValue();
            // Check under the same row lock as the transition. A payload reviewed before an earlier
            // recovery must not reopen a later fence using the earlier incident's balances.
            if (currentGeneration != expectedGeneration) {
                throw new IllegalStateException("tag " + tag + " generation changed from " + expectedGeneration
                        + " to " + currentGeneration + "; re-read trust and review the recovery evidence");
            }
            String state = (String) rows.get(0).get("state");
            if (!"FENCED".equals(state) && !"RECOVERING".equals(state)) {
                throw new IllegalStateException("tag " + tag + " is " + state + "; only a fenced tag is attested");
            }
            // Step 3, B3 (P4): the floor. Never below what the gateway's own durable evidence establishes for the generation
            // being closed; a counter whose init is UNKNOWN is held to its known terms and its status audited. Passing
            // proves only that nothing the gateway recorded was dropped - never that the backup gap was included.
            String evidenceStatus = "not_computed";
            Map<String, BudgetEvidenceService.Counter> floor = Map.of();
            BudgetEvidenceService report = evidence == null ? null : evidence.getIfAvailable();
            if (report != null) {
                // review 49, F4: corrupt or conflicting archived evidence means the evidence is not complete; never
                // attest over it. The operator reviews the named files (docs/operating-notes.md) first.
                List<String> problems = report.archiveProblems();
                if (!problems.isEmpty()) {
                    throw new IllegalStateException("the journal's archive of held settlement evidence has " + problems.size()
                            + " problem(s): " + problems + "; review them before attesting (operating notes, archived evidence)");
                }
                Map<String, BudgetEvidenceService.Counter> counters = report.countersFor(tag, currentGeneration,
                        JdbcBudgetTrustStore.millis(rows.get(0).get("trusted_at"), Long.MAX_VALUE));
                Map<String, Integer> census = new java.util.TreeMap<>();
                for (Map.Entry<String, Long> balance : balances.entrySet()) {
                    BudgetEvidenceService.Counter c = counters.get(balance.getKey());
                    census.merge(c == null ? "NO_EVIDENCE" : c.status().name(), 1, Integer::sum);
                    // the full lower bound when init is known; otherwise settled + held + outstanding, which init (never
                    // negative) can only raise - so every held record counted here is provably inside an accepted balance
                    if (c != null && balance.getValue() < c.attestationFloor()) {
                        meters.counter("pointsman.budget.attest_below_floor").increment();
                        throw new BelowEvidenceFloor("balance " + balance.getValue() + " for " + balance.getKey()
                                + " is below its evidence floor " + c.attestationFloor() + " (init "
                                + (c.init() == null ? "UNKNOWN, not counted" : c.init()) + " + settled " + c.settled()
                                + " + held " + c.held() + " + outstanding " + c.outstanding()
                                + "); read GET /admin/budget/trust/" + tag + "/evidence");
                    }
                }
                long omitted = counters.values().stream().filter(c -> !balances.containsKey(c.counterKey())).count();
                if (omitted > 0) census.put("OMITTED_FENCES_IF_USED", (int) omitted);
                evidenceStatus = census.toString();
                floor = counters;
            }
            long generation = Math.addExact(currentGeneration, 1);
            for (Map.Entry<String, Long> balance : balances.entrySet()) {
                String key = balance.getKey();
                jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, recovery_id, "
                                + "initial_micros, basis, evidence_ref, created_at) values (?, ?, ?, ?, ?, ?, 'ATTESTED', ?, current_timestamp)",
                        key, generation, tag, key.substring(key.lastIndexOf(':') + 1), recoveryId, balance.getValue(),
                        evidenceRef);
            }
            // Step 3, B3/B4: every held record the floor counted for an attested counter is now IN that balance - recorded
            // per (record, counter) in this transaction, so the evidence report stops counting it there and the record
            // becomes archivable once every counter it names is included.
            int inclusions = 0;
            for (Map.Entry<String, Long> balance : balances.entrySet()) {
                BudgetEvidenceService.Counter c = floor.get(balance.getKey());
                if (c == null) continue;
                for (BudgetEvidenceService.HeldRef h : c.heldRecords()) {
                    inclusions += jdbc.update("insert into budget_held_inclusion (event_id, counter_key, recovery_id, tag,"
                            + " generation, cost_micros, sha256, included_at) values (?, ?, ?, ?, ?, ?, ?, current_timestamp)",
                            UUID.fromString(h.eventId()),
                            balance.getKey(), recoveryId, tag, generation, h.costMicros(), h.sha256());
                }
            }
            jdbc.update("update budget_trust set generation = ?, state = 'TRUSTED', recovery_id = ?, trusted_at = current_timestamp, "
                    + "activation_state = 'NONE', activation_id = null, activation_started_at = null, fence_reason = null, "
                    + "updated_at = current_timestamp where tag = ?", generation, recoveryId, tag);
            // Slice S5 (design 6, D13): an attestation is an operator's number, not a derivation. It records NO
            // recovery inclusions, and says so in its audit row: every owed adjustment of an older generation on
            // this tag is PRESERVED by the applier (never re-applied, never voided) until a recovery that derives
            // its balances from the charges includes it, or an operator resolves it with the evidence in hand.
            auditor.record("budget.attest", "budget_tag", tag, Map.of(
                    "generation", generation, "previous_generation", currentGeneration,
                    "counters", balances.size(), "evidence_ref", evidenceRef,
                    "recovery_id", recoveryId.toString(), "inclusions", 0,
                    "owed_older_generation", "preserved: an attestation covers no reservation",
                    "evidence_status", evidenceStatus, "held_inclusions", inclusions));
            return new Attested(tag, generation, recoveryId, balances.size());
        });
        activate(tag);
        // This instance cached the refusal; drop it so the attested generation serves now. Other instances re-read
        // a refused tag within JdbcBudgetTrustStore.UNTRUSTED_RECHECK_MILLIS.
        BudgetTrustStore store = trustStores.getIfAvailable();
        if (store != null) {
            store.invalidate(tag);
        }
        return attested;
    }

    /**
     * STEP 3, B2: fence a TRUSTED tag whose balance the operator knows to be wrong (a lost settlement correction after a
     * restore with the counter store retained, say), so it can be corrected by attestation without editing the database.
     *
     * <p>Order, and why: (1) one transaction locks the row, checks the reviewed generation, sets FENCED with reason
     * {@code operator} and audits - after it commits, no activation can re-complete the epoch (the activator only acts
     * on a TRUSTED row); (2) the Redis epoch of THAT generation is marked inactive, which every replica's reserve script
     * refuses atomically whatever trust it has cached (the engine then re-reads the row and refuses); (3) this
     * instance's cache is dropped. Requests already admitted keep their reservations and settle normally; adjustments of
     * the same generation still apply. A repeat on a tag that is already FENCED or RECOVERING changes nothing in
     * PostgreSQL and re-runs (2): idempotent. If the counter store is unreachable the fence is still durable (and no
     * reservation can be admitted without the counter store anyway); the result says so, and a retry completes (2).
     */
    public Fenced fence(String tag, Long expectedGeneration, String evidenceRef, String reason) {
        if (expectedGeneration == null || expectedGeneration < 1) {
            throw new IllegalArgumentException("expected_generation is required and must be positive: use the generation "
                    + "read from the budget trust inventory");
        }
        if (evidenceRef == null || evidenceRef.isBlank()) {
            throw new IllegalArgumentException("evidence_ref is required: a fence names what shows the balance is wrong");
        }
        Object[] outcome = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "select generation, state from budget_trust where tag = ? for update", tag);
            if (rows.isEmpty()) {
                throw new java.util.NoSuchElementException("no budget trust for tag " + tag);
            }
            long generation = ((Number) rows.get(0).get("generation")).longValue();
            if (generation != expectedGeneration) {
                throw new IllegalStateException("tag " + tag + " is at generation " + generation + ", not "
                        + expectedGeneration + "; re-read trust before fencing");
            }
            String state = (String) rows.get(0).get("state");
            boolean changed = "TRUSTED".equals(state);
            if (changed) {
                jdbc.update("update budget_trust set state = 'FENCED', fence_reason = 'operator', updated_at = current_timestamp "
                        + "where tag = ? and generation = ?", tag, generation);
                auditor.record("budget.fence", "budget_tag", tag, Map.of("generation", generation,
                        "evidence_ref", evidenceRef, "reason", reason == null ? "" : reason,
                        "effect", "budgeted requests refuse 503 budget_recovering until attested"));
            }
            return new Object[] {generation, changed};
        });
        long generation = (Long) outcome[0];
        boolean changed = (Boolean) outcome[1];
        if (changed) {
            meters.counter("pointsman.budget.fenced", "reason", BudgetTrustStore.FenceReason.OPERATOR.wire()).increment();
        }
        Long epoch = null;
        RedisScriptExecutor executor = redis.getIfAvailable();
        if (executor != null) {
            try {
                if (fenceScript == null) {
                    fenceScript = executor.longScript("lua/budget_epoch_fence.lua");
                }
                epoch = executor.evalLong(fenceScript, List.of(LimitRuleEngine.epochKey(tag)), Long.toString(generation));
            } catch (RuntimeException unreachable) {
                epoch = null;   // durable already; a retry completes the Redis half
            }
        }
        BudgetTrustStore store = trustStores.getIfAvailable();
        if (store != null) {
            store.invalidate(tag);
        }
        return new Fenced(tag, generation, changed, epoch);
    }

    private volatile org.springframework.data.redis.core.script.RedisScript<Long> fenceScript;

    /** Activate the attested generation through the protocol: its A2 replaces the older generation's epoch. A failure
     *  here leaves the generation TRUSTED and not ACTIVE, which the engine's next reservation activates. */
    void activate(String tag) {
        RedisScriptExecutor executor = redis.getIfAvailable();
        BudgetTrustStore store = trustStores.getIfAvailable();
        if (executor == null || store == null) {
            return;
        }
        new BudgetEpochActivator(store, meters, java.time.Clock.systemUTC()).activate(executor, tag, List.of());
    }
}

