package io.illg.gateway.core.store;

import io.illg.gateway.core.limit.LimitRule;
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
 * a warning, never a bricked gateway) with ONE exception: a row storing an action the engine does
 * not honour yet ({@link io.illg.gateway.core.limit.LimitAction#isImplemented()}) refuses startup
 * by name. An explicit {@link #reload()} after a write throws to its caller, where a failed
 * reload is a failed write.
 */
@Component
public class LimitRuleSnapshot {

    private static final Logger log = LoggerFactory.getLogger(LimitRuleSnapshot.class);

    private final AtomicReference<Map<UUID, List<LimitRule>>> byScope =
            new AtomicReference<>(Map.of());

    private final LimitRuleRepository repo;

    public LimitRuleSnapshot(LimitRuleRepository repo) {
        this.repo = repo;
    }

    @PostConstruct
    void initialLoad() {
        try {
            reload();
        } catch (UnimplementedActionException e) {
            // NOT the unreadable-table case: the table read fine and a row carries an action the
            // engine would not honour. Booting past it would silently un-enforce a stored control
            // - the lying-controls defect - so this one refuses startup.
            throw e;
        } catch (RuntimeException e) {
            log.warn("limit_rules unreadable on boot - the snapshot is EMPTY (no rules resolve "
                    + "until a reload succeeds): {}", e.toString());
        }
    }

    /** One DB read → one atomic swap. Called at boot and, later, after each committed write. */
    @Transactional(readOnly = true)
    public void reload() {
        Map<UUID, List<LimitRule>> fresh = new LinkedHashMap<>();
        for (LimitRuleEntity entity : repo.findAll()) {
            LimitRule rule = entity.toDomain();
            if (!rule.action().isImplemented()) {
                // the write path refuses these, so such a row was hand-inserted - the case the
                // load-through-the-constructor guard exists for
                throw new UnimplementedActionException("limit rule " + rule.id() + " stores action "
                        + rule.action().name() + ", which is not yet implemented - refusing to "
                        + "load a rule the engine would not honour (remove the row or wait for "
                        + "the action's rung to ship)");
            }
            fresh.computeIfAbsent(rule.scopeId(), k -> new ArrayList<>()).add(rule);
        }
        Map<UUID, List<LimitRule>> immutable = new LinkedHashMap<>();
        fresh.forEach((scope, rules) -> immutable.put(scope, List.copyOf(rules)));
        byScope.set(Map.copyOf(immutable));
    }

    /** Every rule attached at {@code scopeId}; empty when it holds none. The resolver's source. */
    public List<LimitRule> rulesAt(UUID scopeId) {
        return byScope.get().getOrDefault(scopeId, List.of());
    }

    /** A stored action the engine does not honour. Distinct from an unreadable table so the boot
     *  guard can tell "cannot read the rules" (degrade to empty, warn) from "read a rule nothing
     *  will enforce" (refuse startup). */
    public static final class UnimplementedActionException extends IllegalStateException {
        UnimplementedActionException(String message) {
            super(message);
        }
    }
}
