package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.policy.PolicyValue;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The policy values as an in-memory snapshot KEYED BY SCOPE - the {@link LimitRuleSnapshot}
 * pattern for the {@link LimitRuleSnapshot}'s reasons: low-cardinality configuration that the
 * shadow (and, after the flip, the decider) reads on every request, loaded whole, swapped
 * atomically after a committed write, never queried per request. The Arc D shadow's cost
 * budget is CPU, not I/O - that is this class's whole job.
 *
 * <p>Rows load THROUGH THE DOMAIN CONSTRUCTOR and the closed vocabularies, so a malformed row
 * is rejected at load. Boot is guarded (unreadable table = EMPTY snapshot + warning, never a
 * bricked gateway); an explicit {@link #reload()} after a write throws to its caller, where a
 * failed reload is a failed write.
 */
@Component
public class PolicyValueSnapshot {

    private static final Logger log = LoggerFactory.getLogger(PolicyValueSnapshot.class);

    private final AtomicReference<Map<UUID, List<PolicyValue>>> byScope =
            new AtomicReference<>(Map.of());
    private final Object reloadLock = new Object();

    private final PolicyValueRepository repo;

    public PolicyValueSnapshot(PolicyValueRepository repo) {
        this.repo = repo;
    }

    @PostConstruct
    void initialLoad() {
        try {
            reload();
        } catch (RuntimeException e) {
            log.warn("policy_value unreadable on boot - the snapshot is EMPTY (the shadow "
                    + "reports no_data until a reload succeeds): {}", e.toString());
        }
    }

    /** One DB read, one atomic swap - boot, and after each committed policy write. */
    @Transactional(readOnly = true)
    public void reload() {
        synchronized (reloadLock) {   // serialized: a stale read never overtakes a fresh one (slice B)
            Map<UUID, List<PolicyValue>> fresh = new LinkedHashMap<>();
            for (PolicyValueEntity entity : repo.findAll()) {
                PolicyValue value = entity.toDomain();
                fresh.computeIfAbsent(value.scopeId(), k -> new ArrayList<>()).add(value);
            }
            Map<UUID, List<PolicyValue>> immutable = new LinkedHashMap<>();
            fresh.forEach((scope, values) -> immutable.put(scope, List.copyOf(values)));
            byScope.set(Map.copyOf(immutable));
        }
    }

    /** Every policy value attached at {@code scopeId}; empty when it holds none. */
    public List<PolicyValue> at(UUID scopeId) {
        return byScope.get().getOrDefault(scopeId, List.of());
    }
}
