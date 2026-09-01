package dev.pointsman.gateway.core.limit;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * THE ENGINE READS WHAT WAS WRITTEN: walk the request's scope path root-first, collect the rules
 * at every level, resolve each against the request's attributes, and produce the set of counters
 * the request is checked against. This IS the live resolution: {@code LimitRuleEngine.attempt}
 * calls {@link #resolve} on every request (resolveFor), and the counters it returns are the ones
 * reserved against. (The "nothing calls this yet" note that stood here described the pre-wiring
 * state and outlived it - the class resolves; the ENGINE enforces.)
 *
 * <p>Pure logic, no framework, no I/O: rules arrive through a function (the store's snapshot
 * supplies {@code snapshot::rulesAt} when a caller exists), so the whole composition space is
 * unit-testable without a context - the core discipline.
 *
 * <h2>The composition ruling (take as ruled)</h2>
 * <b>{@code count_by} naming SCOPE resolves to the RULE'S OWN scope, never the request's.</b>
 * This is the load-bearing clause: a company-wide budget's counter must aggregate across all the
 * company's teams. Resolved to the request's team instead, every team would get its own copy of
 * the company ceiling, and four teams could spend four times what was configured.
 *
 * <p><b>Identity</b> = amount + window + applies_when pairs + count_by names and their RESOLVED
 * values + the ACTION. <b>Identical identities COMPOSE, tightest wins. Everything else STACKS.</b>
 * The action joined the identity when the engine learned to read it: rules whose actions differ
 * mean different things (an alarm, a wall) and STACK - composed instead, a warn at a lower number
 * would swallow a block at a higher one wholesale, and the only rule that refuses would never
 * fire (the {@code CounterIdentity} doc holds the full argument).
 *
 * <h2>Empty {@code count_by} means count by the rule's scope - stated, because the pins force it</h2>
 * An empty {@code count_by} is "one shared counter" - and shared means shared AT THE RULE'S
 * SCOPE (design.md 8.3's subject=SCOPE; the ruling's own example has both shared budgets
 * "counting by scope"). Read literally as no-names-no-values, an org's shared rule and its app's
 * shared rule would have IDENTICAL identity and compose into one counter - merging two levels'
 * independent ceilings, contradicting both the ruling's example and the per-level counters the
 * engine keeps today. So empty {@code count_by} normalizes to {@code [scope]} here, in one
 * place, before identity is computed.
 *
 * <h2>The two absent-attribute rulings (decided now, reachable when sessions exist)</h2>
 * A rule whose {@code applies_when} names an attribute the request does not carry DOES NOT
 * MATCH - a rule governing a particular session does not govern a request with no session; the
 * safe direction, explicit rather than incidental. A rule whose {@code count_by} names an
 * attribute the request does not carry is SKIPPED - there is no counter to honestly bucket into,
 * and inventing one would silently merge unrelated traffic under a bucket nobody configured.
 */
public final class LimitResolver {

    private LimitResolver() {
    }

    /**
     * Resolve the counters for one request.
     *
     * @param path              the request credential's scope path (target-to-root)
     * @param requestAttributes the attribute values this request carries (principal, credential,
     *                          model, ... - whatever the intake knows); SCOPE is never read from
     *                          here (see the ruling)
     * @param rulesAtScope      the rules attached at a scope - the store snapshot's lookup
     */
    public static List<LimitCounter> resolve(ScopePath path,
                                             Map<LimitAttribute, String> requestAttributes,
                                             Function<UUID, List<LimitRule>> rulesAtScope) {
        return resolve(path, requestAttributes, rulesAtScope, List.of());
    }

    /**
     * Resolve the counters for one request, with the platform ceiling appended.
     *
     * @param platformRules the synthesized platform ceilings ({@link PlatformCeiling}), applied
     *                      AFTER the walk as a fixed platform level above every path
     */
    public static List<LimitCounter> resolve(ScopePath path,
                                             Map<LimitAttribute, String> requestAttributes,
                                             Function<UUID, List<LimitRule>> rulesAtScope,
                                             List<LimitRule> platformRules) {
        Map<LimitAttribute, String> attributes =
                requestAttributes == null ? Map.of() : requestAttributes;
        Map<CounterIdentity, LimitCounter> counters = new LinkedHashMap<>();

        List<ScopeRef> refs = path.fromTargetToRoot();
        for (int i = refs.size() - 1; i >= 0; i--) {          // root-first, the walk's idiom
            for (LimitRule rule : rulesAtScope.apply(refs.get(i).id())) {
                apply(rule, attributes, counters);
            }
        }
        // THE PLATFORM LEVEL, appended once after the walk - DELIBERATELY NOT a scope in the
        // tenant tree. The governing principle is that roles never navigate above the root, and
        // this ceiling belongs to the operator's boundary rather than inside anyone's: even
        // though every path ends at a PLATFORM-kind root ref, the ceiling does not attach to
        // that per-deployment scope - it rides configuration, counts by its own fixed identity,
        // and is therefore the same counter regardless of which tenant the request came from.
        if (platformRules != null) {
            for (LimitRule rule : platformRules) {
                apply(rule, attributes, counters);
            }
        }
        return List.copyOf(counters.values());
    }

    /** One rule against one request: match, resolve its counting dimensions, merge by identity. */
    private static void apply(LimitRule rule, Map<LimitAttribute, String> attributes,
                              Map<CounterIdentity, LimitCounter> counters) {
        if (!appliesTo(rule, attributes)) {
            return;
        }
        Map<LimitAttribute, String> countByResolved = resolveCountBy(rule, attributes);
        if (countByResolved == null) {
            return;   // count_by names an attribute this request does not carry: skipped
        }
        CounterIdentity identity = new CounterIdentity(
                rule.amount(), rule.window(), rule.appliesWhen(), countByResolved, rule.action());
        counters.merge(identity, counterOf(identity, rule), LimitResolver::tighter);
    }

    /** ALL applies_when pairs must hold; an attribute the request does not carry does not match. */
    private static boolean appliesTo(LimitRule rule, Map<LimitAttribute, String> attributes) {
        for (Map.Entry<LimitAttribute, String> required : rule.appliesWhen().entrySet()) {
            String carried = attributes.get(required.getKey());
            if (carried == null || !carried.equals(required.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * The count_by names, each resolved to its value for THIS request - or null when the request
     * does not carry a named attribute (the rule is skipped: no honest bucket exists). SCOPE
     * resolves to THE RULE'S OWN scope - the load-bearing ruling - and an empty count_by
     * normalizes to exactly that (see the class doc).
     */
    private static Map<LimitAttribute, String> resolveCountBy(LimitRule rule,
                                                              Map<LimitAttribute, String> attributes) {
        List<LimitAttribute> countBy = rule.countBy().isEmpty()
                ? List.of(LimitAttribute.SCOPE)
                : rule.countBy();
        Map<LimitAttribute, String> resolved = new LinkedHashMap<>();
        for (LimitAttribute name : countBy) {
            if (name == LimitAttribute.SCOPE) {
                resolved.put(name, rule.scopeId().toString());   // the rule's own, NEVER the request's
                continue;
            }
            String value = attributes.get(name);
            if (value == null) {
                return null;
            }
            resolved.put(name, value);
        }
        return resolved;
    }

    private static LimitCounter counterOf(CounterIdentity identity, LimitRule rule) {
        return new LimitCounter(identity, rule.budget(), rule.action(),
                rule.actionAppliesTo(), rule.actionDuration(), rule.id(), rule.degradeTo(),
                rule.scopeId());
    }

    /** Identical identities compose: the TIGHTER rule wins wholesale (budget AND action - one
     *  rule, one decision); on equal budgets the earlier (root-first) counter stands. */
    private static LimitCounter tighter(LimitCounter existing, LimitCounter candidate) {
        return candidate.budget().compareTo(existing.budget()) < 0 ? candidate : existing;
    }
}
