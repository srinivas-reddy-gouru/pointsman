package io.illg.gateway.routing;

import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.tenancy.ModelBudgetChecker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Budget-aware filter: drops candidates whose per-model budget is exhausted so the request reroutes to
 * a comparable, still-affordable model. A no-op when no per-model budgets are configured (zero extra
 * queries). Throws {@code 402} only if <em>every</em> candidate is over budget.
 */
@Component
public class BudgetFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(BudgetFilter.class);

    private final ModelBudgetChecker budgetChecker;

    public BudgetFilter(ModelBudgetChecker budgetChecker) {
        this.budgetChecker = budgetChecker;
    }

    @Override
    public String name() {
        return "budget";
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        if (!budgetChecker.anyModelBudgetsConfigured()) {
            return candidates;
        }
        List<RouteCandidate> affordable = candidates.stream()
                .filter(c -> budgetChecker.isWithinBudget(c.model()))
                .toList();
        if (affordable.isEmpty()) {
            throw BudgetExceededException.allCandidatesExhausted(context.groupName());
        }
        if (affordable.size() < candidates.size()) {
            log.info("[group '{}'] budget filter: {}/{} candidates affordable",
                    context.groupName(), affordable.size(), candidates.size());
        }
        return affordable;
    }
}
