package dev.pointsman.gateway.ratelimit;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The trust store for engine tests without PostgreSQL: every tag starts trusted at generation 1 with its epoch not
 * yet installed, exactly as a tag created after installation does in {@link JdbcBudgetTrustStore}. A fence is
 * recorded and sticks until {@link #attest} opens a new generation.
 */
public class InMemoryBudgetTrustStore implements BudgetTrustStore {

    private final Map<String, Long> generations = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Long>> inits = new ConcurrentHashMap<>();
    private final Map<String, Long> trustedAt = new ConcurrentHashMap<>();
    private final Set<String> installed = ConcurrentHashMap.newKeySet();
    private final Map<String, FenceReason> fences = new ConcurrentHashMap<>();

    @Override
    public Optional<Trust> trusted(String tag) {
        if (fences.containsKey(tag)) {
            return Optional.empty();
        }
        long generation = generations.computeIfAbsent(tag, t -> 1L);
        return Optional.of(new Trust(generation, inits.getOrDefault(tag, Map.of()),
                trustedAt.getOrDefault(tag, 0L)));
    }

    @Override
    public boolean fenced(String tag, long generation, FenceReason reason) {
        if (reason == FenceReason.EPOCH_MISSING && !installed.contains(tag + "#" + generation)) {
            return true;
        }
        fences.put(tag, reason);
        return false;
    }

    @Override
    public void epochInstalled(String tag, long generation) {
        installed.add(tag + "#" + generation);
    }

    /** The recorded fence for a tag, or null. */
    public FenceReason fenceOf(String tag) {
        return fences.get(tag);
    }

    /** An operator attestation at {@code atMillis}: a new generation with explicit starting balances. */
    public void attest(String tag, Map<String, Long> balances, long atMillis) {
        generations.merge(tag, 2L, (old, two) -> old + 1);
        inits.put(tag, Map.copyOf(balances));
        trustedAt.put(tag, atMillis);
        fences.remove(tag);
    }
}
