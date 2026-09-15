package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * THE ONE PLACE A BUDGET EPOCH IS ACTIVATED (budget recovery design, "Phase 1 correction: epoch activation protocol").
 * The limits engine, the one-time installation and operator attestation all activate through here.
 *
 * <h2>The protocol</h2>
 * <ol>
 *   <li>A1: claim activation durably (NONE, or an expired ACTIVATING lease, becomes ACTIVATING with a new id);</li>
 *   <li>A2: write the Redis epoch INACTIVE with that id - it admits nothing yet;</li>
 *   <li>A3: acknowledge durably (ACTIVATING becomes ACTIVE, only for the same id);</li>
 *   <li>A4: flip the epoch active, only when generation and id match the ACTIVE row. Any replica may run it.</li>
 * </ol>
 * So traffic is admitted only against an epoch whose activation PostgreSQL has durably recorded. An interruption
 * before A3 leaves an epoch that admitted nothing, which a later claim may replace. After A3, a missing epoch is a loss.
 *
 * <p>Stateless apart from test pauses; one instance per engine, installation and attestation service is fine.
 */
public class BudgetEpochActivator {

    private static final Logger log = LoggerFactory.getLogger(BudgetEpochActivator.class);

    /** How long an ACTIVATING claim is honoured before another replica may take it over. */
    static final long LEASE_MILLIS = 30_000;

    /** What an activation attempt concluded. */
    public enum Outcome {
        /** The epoch is durably ACTIVE and admits traffic: rerun the reservation. */
        ACTIVE,
        /** Another claim is in progress: refuse this request (retryable), never fence. */
        IN_PROGRESS,
        /** The durable and Redis state disagree in a way only a loss explains: fence. */
        LOST,
        /** The tag is not trusted (fenced or recovering): refuse. */
        UNTRUSTED
    }

    /** Test seam: pause at the two points the design's deterministic tests interleave. */
    public interface Pauses {
        /** After step A1 (the durable claim), before step A2 writes Redis. */
        default void afterClaim(String tag) {
        }

        default void afterEpochWritten(String tag) {
        }

        default void afterAcknowledged(String tag) {
        }
    }

    private final BudgetTrustStore store;
    private final MeterRegistry meters;
    private final Clock clock;
    private volatile Pauses pauses = new Pauses() { };
    private volatile RedisScript<Long> activateScript;
    private volatile RedisScript<Long> completeScript;

    public BudgetEpochActivator(BudgetTrustStore store, MeterRegistry meters, Clock clock) {
        this.store = store;
        this.meters = meters;
        this.clock = clock;
    }

    /** Test seam only. */
    public void pauses(Pauses pauses) {
        this.pauses = pauses == null ? new Pauses() { } : pauses;
    }

    /**
     * Bring the tag's trusted generation to ACTIVE, or say why not. {@code adoptKeys} are pre-fence counters the
     * one-time installation adopts into the new epoch's set (empty everywhere else).
     */
    public Outcome activate(RedisScriptExecutor executor, String tag, List<String> adoptKeys) {
        BudgetTrustStore.State state = store.read(tag);
        if (!state.trusted()) {
            return count(Outcome.UNTRUSTED);
        }
        if (state.activation() == BudgetTrustStore.Activation.ACTIVE) {
            return count(complete(executor, tag, state));
        }
        if (state.activation() == BudgetTrustStore.Activation.ACTIVATING
                && clock.millis() - state.activationStartedAtMillis() < LEASE_MILLIS) {
            return count(Outcome.IN_PROGRESS);
        }
        Optional<BudgetTrustStore.Claim> claimed = store.claimActivation(tag, state.generation(), LEASE_MILLIS);
        if (claimed.isEmpty()) {
            BudgetTrustStore.State now = store.read(tag);   // lost the claim race: someone else is activating
            return count(now.activation() == BudgetTrustStore.Activation.ACTIVE
                    ? complete(executor, tag, now) : Outcome.IN_PROGRESS);
        }
        BudgetTrustStore.Claim claim = claimed.get();
        UUID id = claim.id();
        pauses.afterClaim(tag);
        List<String> args = new ArrayList<>(adoptKeys.size() + 3);
        args.add(Long.toString(state.generation()));
        args.add(id.toString());
        args.add(Long.toString(claim.seq()));
        args.addAll(adoptKeys);
        Long written = executor.evalLong(activateScript(executor),
                List.of(LimitRuleEngine.epochKey(tag), LimitRuleEngine.countersKey(tag)), args.toArray(String[]::new));
        if (written != null && written == -1L) {
            // Our claim is stale: a newer claim (our lease expired while we paused) owns this generation's inactive
            // epoch. The script refused atomically, so the successor's epoch is untouched; stand down. Never a loss.
            return count(Outcome.IN_PROGRESS);
        }
        if (written == null || written != 1) {
            // An active epoch of this or a newer generation. If PostgreSQL no longer carries our claim, a successor
            // finished activating it: stand down. This read only chooses the outcome; the script already refused.
            if (!id.equals(store.read(tag).activationId())) {
                return count(Outcome.IN_PROGRESS);
            }
            // PostgreSQL still holds our claim while Redis holds an active epoch it may not replace: the stores
            // disagree about which activation admitted traffic, and nothing here can prove which one is right.
            log.error("budget epoch activation for tag {} generation {} found an active epoch it may not replace; "
                    + "fencing rather than guessing", tag, state.generation());
            return count(Outcome.LOST);
        }
        pauses.afterEpochWritten(tag);
        if (!store.acknowledgeActivation(tag, state.generation(), id)) {
            return count(Outcome.IN_PROGRESS);   // taken over after our lease; our inactive epoch admitted nothing
        }
        pauses.afterAcknowledged(tag);
        return count(complete(executor, tag, store.read(tag)));
    }

    /** Step A4 for a row the caller read as ACTIVE: flip the epoch active if it matches; a missing epoch is a loss. */
    Outcome complete(RedisScriptExecutor executor, String tag, BudgetTrustStore.State active) {
        if (active.activation() != BudgetTrustStore.Activation.ACTIVE) {
            return Outcome.IN_PROGRESS;
        }
        Long completed = executor.evalLong(completeScript(executor), List.of(LimitRuleEngine.epochKey(tag)),
                Long.toString(active.generation()),
                active.activationId() == null ? "-" : active.activationId().toString());
        if (completed != null && completed == 1) {
            return Outcome.ACTIVE;
        }
        return Outcome.LOST;   // -1: epoch gone after durable ACTIVE; 0: generation or id disagrees with the ACTIVE row
    }

    private Outcome count(Outcome outcome) {
        meters.counter("pointsman.budget.activation", "outcome", outcome.name().toLowerCase(java.util.Locale.ROOT))
                .increment();
        return outcome;
    }

    private RedisScript<Long> activateScript(RedisScriptExecutor executor) {
        if (activateScript == null) {
            activateScript = executor.longScript("lua/budget_epoch_activate.lua");
        }
        return activateScript;
    }

    private RedisScript<Long> completeScript(RedisScriptExecutor executor) {
        if (completeScript == null) {
            completeScript = executor.longScript("lua/budget_epoch_complete.lua");
        }
        return completeScript;
    }
}
