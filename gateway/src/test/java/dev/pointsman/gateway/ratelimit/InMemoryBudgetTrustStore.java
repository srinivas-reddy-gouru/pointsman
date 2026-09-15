package dev.pointsman.gateway.ratelimit;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The trust store for engine tests without PostgreSQL, with {@link JdbcBudgetTrustStore}'s semantics: a tag with no
 * row starts TRUSTED at generation 1 with activation NONE; claims are compare-and-set with a lease; a fence sticks
 * until {@link #attest} opens a new generation. One instance models one shared database, so two engines given the same
 * instance behave as two replicas.
 */
public class InMemoryBudgetTrustStore implements BudgetTrustStore {

    private static final class Row {
        long generation = 1;
        String state = "TRUSTED";
        Activation activation = Activation.NONE;
        UUID activationId;
        long activationSeq;
        long activationStartedAt;
        long trustedAt;
        Map<String, Long> inits = Map.of();
        FenceReason fence;
    }

    private final Map<String, Row> rows = new ConcurrentHashMap<>();
    private volatile long now = 0;

    private Row row(String tag) {
        return rows.computeIfAbsent(tag, t -> new Row());
    }

    /** The store's clock, for lease tests. */
    public void now(long millis) {
        this.now = millis;
    }

    @Override
    public synchronized Optional<Trust> trusted(String tag) {
        Row r = row(tag);
        if (!"TRUSTED".equals(r.state) || r.activation != Activation.ACTIVE) {
            return Optional.empty();
        }
        return Optional.of(new Trust(r.generation, r.inits, r.trustedAt));
    }

    @Override
    public synchronized State read(String tag) {
        Row r = row(tag);
        return new State(r.generation, r.state, r.activation, r.activationId, r.activationStartedAt);
    }

    @Override
    public synchronized Optional<Claim> claimActivation(String tag, long generation, long leaseMillis) {
        Row r = row(tag);
        boolean claimable = r.activation == Activation.NONE
                || (r.activation == Activation.ACTIVATING && r.activationStartedAt < now - leaseMillis);
        if (!"TRUSTED".equals(r.state) || r.generation != generation || !claimable) {
            return Optional.empty();
        }
        r.activation = Activation.ACTIVATING;
        r.activationId = UUID.randomUUID();
        r.activationSeq += 1;
        r.activationStartedAt = now;
        return Optional.of(new Claim(r.activationId, r.activationSeq));
    }

    @Override
    public synchronized boolean acknowledgeActivation(String tag, long generation, UUID activationId) {
        Row r = row(tag);
        if (r.generation != generation || r.activation != Activation.ACTIVATING || !activationId.equals(r.activationId)) {
            return false;
        }
        r.activation = Activation.ACTIVE;
        return true;
    }

    @Override
    public synchronized void fence(String tag, long generation, FenceReason reason) {
        Row r = row(tag);
        if (r.generation == generation && "TRUSTED".equals(r.state)) {
            r.state = "FENCED";
            r.fence = reason;
        }
    }

    @Override
    public void invalidate(String tag) {
        // nothing cached
    }

    /** The recorded fence for a tag, or null. */
    public synchronized FenceReason fenceOf(String tag) {
        return row(tag).fence;
    }

    /** An operator attestation at {@code atMillis}: a new generation, not yet activated, with explicit balances. */
    public synchronized void attest(String tag, Map<String, Long> balances, long atMillis) {
        Row r = row(tag);
        r.generation += 1;
        r.state = "TRUSTED";
        r.activation = Activation.NONE;
        r.activationId = null;
        r.inits = Map.copyOf(balances);
        r.trustedAt = atMillis;
        r.fence = null;
    }
}
