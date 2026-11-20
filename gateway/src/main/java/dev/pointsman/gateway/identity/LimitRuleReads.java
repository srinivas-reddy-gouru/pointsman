package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleRepository;
import dev.pointsman.gateway.tenancy.BudgetReset;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The admin read surface's ONE source for a node's own limit values since the columns retired:
 * the node's RULE rows, by derived id. The response DTOs keep their exact shape - same fields,
 * same JSON - with the values read from the only place they live. Concurrency stays on the
 * entity (the surviving column) and does not come through here.
 */
@Component
public class LimitRuleReads {

    /** A node's own configured limits, as the DTOs have always shown them. */
    public record LimitValues(Integer rpm, Integer tpm, BigDecimal budget, BudgetReset window) {
        public static final LimitValues NONE = new LimitValues(null, null, null, null);
    }

    private final LimitRuleRepository rules;

    public LimitRuleReads(LimitRuleRepository rules) {
        this.rules = rules;
    }

    public LimitValues of(String level, UUID rowId) {
        Integer rpm = intOf(level, "rpm", rowId);
        Integer tpm = intOf(level, "tpm", rowId);
        BigDecimal budget = null;
        BudgetReset window = null;
        var budgetRule = rules.findById(Derivation.limitRuleId(level, "budget", rowId));
        if (budgetRule.isPresent()) {
            var domain = budgetRule.get().toDomain();
            budget = domain.budget();
            window = switch (domain.window().unit()) {
                case DAY -> BudgetReset.DAILY;
                case WEEK -> BudgetReset.WEEKLY;
                default -> BudgetReset.MONTHLY;
            };
        }
        return new LimitValues(rpm, tpm, budget, window);
    }

    /** A PAGE's own limits in ONE query - the list endpoints' O(page) discipline
     *  (M-EFFECTIVE-FROM-SERVER): three derived ids per row, one findAllById for the lot. */
    public java.util.Map<UUID, LimitValues> ofAll(String level, java.util.List<UUID> rowIds) {
        java.util.List<UUID> ruleIds = new java.util.ArrayList<>(rowIds.size() * 3);
        for (UUID rowId : rowIds) {
            ruleIds.add(Derivation.limitRuleId(level, "rpm", rowId));
            ruleIds.add(Derivation.limitRuleId(level, "tpm", rowId));
            ruleIds.add(Derivation.limitRuleId(level, "budget", rowId));
        }
        java.util.Map<UUID, dev.pointsman.gateway.core.store.LimitRuleEntity> byId = new java.util.HashMap<>();
        rules.findAllById(ruleIds).forEach(e -> byId.put(e.toDomain().id(), e));
        java.util.Map<UUID, LimitValues> out = new java.util.HashMap<>();
        for (UUID rowId : rowIds) {
            Integer rpm = intFrom(byId.get(Derivation.limitRuleId(level, "rpm", rowId)));
            Integer tpm = intFrom(byId.get(Derivation.limitRuleId(level, "tpm", rowId)));
            BigDecimal budget = null;
            BudgetReset window = null;
            var b = byId.get(Derivation.limitRuleId(level, "budget", rowId));
            if (b != null) {
                var domain = b.toDomain();
                budget = domain.budget();
                window = switch (domain.window().unit()) {
                    case DAY -> BudgetReset.DAILY;
                    case WEEK -> BudgetReset.WEEKLY;
                    default -> BudgetReset.MONTHLY;
                };
            }
            out.put(rowId, new LimitValues(rpm, tpm, budget, window));
        }
        return out;
    }

    private static Integer intFrom(dev.pointsman.gateway.core.store.LimitRuleEntity e) {
        return e == null ? null : e.toDomain().budget().intValue();
    }

    private Integer intOf(String level, String kind, UUID rowId) {
        return rules.findById(Derivation.limitRuleId(level, kind, rowId))
                .map(e -> e.toDomain().budget().intValue()).orElse(null);
    }
}
