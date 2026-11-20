package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.limit.LimitRule;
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
 * The limit rules as an in-memory snapshot KEYED BY SCOPE - the guardrail-settings pattern, and
 * it fits for the same reasons it fit there: rules are low-cardinality configuration read on
 * (eventually) every request, loaded whole in one pass, swapped atomically after a committed
 * write - never queried per request. {@link #rulesAt} is a pure memory read; the resolver takes
 * it as its rule source ({@code snapshot::rulesAt}) when a caller exists.
 *
 * <p>THE REQUEST PATH READS THIS on every decision since the flip - the engine resolves against
 * {@link #rulesAt} and the rules decide alone.
 *
 * <p>Rows load THROUGH THE DOMAIN CONSTRUCTOR ({@code toDomain}), so a malformed row - an
 * out-of-vocabulary attribute, a lost anchor half, a non-positive budget - is rejected at load
 * rather than resolved against. Boot is guarded (an unreadable table means an EMPTY snapshot and
 * a warning, never a bricked gateway). An explicit {@link #reload()} after a write throws to its
 * caller, where a failed reload is a failed write.
 */
@Component
public class LimitRuleSnapshot {

    private static final Logger log = LoggerFactory.getLogger(LimitRuleSnapshot.class);

    private final AtomicReference<Map<UUID, List<LimitRule>>> byScope =
            new AtomicReference<>(Map.of());
    private final Object reloadLock = new Object();

    private final LimitRuleRepository repo;

    public LimitRuleSnapshot(LimitRuleRepository repo) {
        this.repo = repo;
    }

    @PostConstruct
    void initialLoad() {
        try {
            reload();
        } catch (RuntimeException e) {
            log.warn("limit_rules unreadable on boot - the snapshot is EMPTY (no rules resolve "
                    + "until a reload succeeds): {}", e.toString());
        }
    }

    /** One DB read → one atomic swap. Called at boot and, later, after each committed write.
     *  (The unimplemented-action startup refusal retired with the ladder's last rung: every
     *  stored action is honoured, so a malformed row is back to being the only load hazard.) */
    @Transactional(readOnly = true)
    public void reload() {
        // SERIALIZED (multi-instance slice B): since M-1 a control write reloads twice on the
        // writing instance - after commit, and again when its own control.changed message
        // arrives on the pub/sub thread. Two reloads that interleave can set an OLDER read over
        // a newer one; holding the lock across read-and-swap means a reload that sets last also
        // read last. Reloads are rare and small; the lock costs nothing the request path sees
        // (rulesAt reads the reference without it).
        synchronized (reloadLock) {
            Map<UUID, List<LimitRule>> fresh = new LinkedHashMap<>();
            for (LimitRuleEntity entity : repo.findAll()) {
                LimitRule rule = entity.toDomain();
                fresh.computeIfAbsent(rule.scopeId(), k -> new ArrayList<>()).add(rule);
            }
            Map<UUID, List<LimitRule>> immutable = new LinkedHashMap<>();
            fresh.forEach((scope, rules) -> immutable.put(scope, List.copyOf(rules)));
            byScope.set(Map.copyOf(immutable));
        }
    }

    /** Every rule attached at {@code scopeId}; empty when it holds none. The resolver's source. */
    public List<LimitRule> rulesAt(UUID scopeId) {
        return byScope.get().getOrDefault(scopeId, List.of());
    }
}
