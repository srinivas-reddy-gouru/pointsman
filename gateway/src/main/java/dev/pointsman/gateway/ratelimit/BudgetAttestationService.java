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

    public BudgetAttestationService(JdbcTemplate jdbc, TransactionTemplate tx, AdminAuditor auditor,
                                    ObjectProvider<RedisScriptExecutor> redis,
                                    ObjectProvider<BudgetTrustStore> trustStores,
                                    io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
        this.trustStores = trustStores;
        this.jdbc = jdbc;
        this.tx = tx;
        this.auditor = auditor;
        this.redis = redis;
    }

    public record TrustRow(String tag, long generation, String state, String activation) { }

    public record Attested(String tag, long generation, UUID recoveryId, int counters) { }

    public List<TrustRow> list() {
        return jdbc.query("select tag, generation, state, activation_state from budget_trust "
                        + "order by state <> 'FENCED', tag",
                (rs, i) -> new TrustRow(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4)));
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
                    "select generation, state from budget_trust where tag = ? for update", tag);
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
            long generation = Math.addExact(currentGeneration, 1);
            for (Map.Entry<String, Long> balance : balances.entrySet()) {
                String key = balance.getKey();
                jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, recovery_id, "
                                + "initial_micros, basis, evidence_ref, created_at) values (?, ?, ?, ?, ?, ?, 'ATTESTED', ?, current_timestamp)",
                        key, generation, tag, key.substring(key.lastIndexOf(':') + 1), recoveryId, balance.getValue(),
                        evidenceRef);
            }
            jdbc.update("update budget_trust set generation = ?, state = 'TRUSTED', recovery_id = ?, trusted_at = current_timestamp, "
                    + "activation_state = 'NONE', activation_id = null, activation_started_at = null, "
                    + "updated_at = current_timestamp where tag = ?", generation, recoveryId, tag);
            // Slice S5 (design 6, D13): an attestation is an operator's number, not a derivation. It records NO
            // recovery inclusions, and says so in its audit row: every owed adjustment of an older generation on
            // this tag is PRESERVED by the applier (never re-applied, never voided) until a recovery that derives
            // its balances from the charges includes it, or an operator resolves it with the evidence in hand.
            auditor.record("budget.attest", "budget_tag", tag, Map.of(
                    "generation", generation, "previous_generation", currentGeneration,
                    "counters", balances.size(), "evidence_ref", evidenceRef,
                    "recovery_id", recoveryId.toString(), "inclusions", 0,
                    "owed_older_generation", "preserved: an attestation covers no reservation"));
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

