package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.core.policy.PolicyComposer;
import dev.pointsman.gateway.core.policy.PolicyKey;
import dev.pointsman.gateway.core.policy.PolicySubject;
import dev.pointsman.gateway.core.policy.PolicyValue;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.PolicyValueSnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Arc D step 3: the tree-side allow-list composes ALONGSIDE the four-level intersection, and
 * the two composed results are compared - never a boolean. The old side keeps deciding; this
 * class only counts and, on disagreement, says WHICH LEVEL differed, because an agreement rate
 * that cannot name the differing policy means nothing.
 *
 * <p>The two sides, and why neither is a new implementation (the census's condition for
 * adding this on purpose):
 * <ul>
 *   <li>LEFT: {@link EffectiveAllowSetCalculator#rawIntersection} - the calculator's own
 *       intersection stage, exposed rather than restated. The comparable object is the raw
 *       intersection, before successor expansion and the lifecycle filter, because the
 *       registry post-processing applies identically downstream of either side.</li>
 *   <li>RIGHT: {@link PolicyComposer#intersect} over the stored rows along the REAL path -
 *       SCOPE rows at each scope, the credential's CREDENTIAL row - plus the USER level read
 *       from the bundle as a COMPUTED contribution: the honest interim (users are not
 *       principals yet, so no stored PRINCIPAL rows exist), which also means the user level
 *       can never disagree - both sides read the same column.</li>
 * </ul>
 *
 * <p>THE THREE-WAY OUTCOME, because absent data must be distinguishable from a real
 * disagreement: {@code agree}; {@code no_data} - a level's column is EXPLICIT but its
 * projected row is ABSENT (a projection gap: the flip's fallback trigger, not evidence of
 * drift); {@code disagree} - a level's stored set differs from its column, or a row exists
 * where the column says INHERIT (a phantom). Worst outcome wins the counter; disagreements
 * are additionally tagged with the level and logged once, structurally, with both spellings.
 *
 * <p>COST: the rows come from {@link PolicyValueSnapshot} - pure memory, the settings-table
 * pattern - so the shadow's price is CPU only. Even so, THE FLAG DEFAULTS OFF: the overhead
 * gate (no-shadow baseline banked first) is the arc's own rule, and the flag flips in its own
 * commit with the measured delta recorded.
 */
@Component
public class AllowSetShadow {

    private static final Logger log = LoggerFactory.getLogger(AllowSetShadow.class);
    static final String COUNTER = "pointsman.shadow.allow.comparisons";

    private final boolean enabled;
    private final PolicyValueSnapshot policies;

    public AllowSetShadow(@Value("${pointsman.shadow.allow.enabled:false}") boolean enabled,
                          PolicyValueSnapshot policies) {
        this.enabled = enabled;
        this.policies = policies;
    }

    public boolean enabled() {
        return enabled;
    }

    /** Compares the two compositions for one request; never throws, never affects the answer. */
    public void observe(MeterRegistry meters, IdentityBundle bundle, ScopePath path) {
        if (!enabled || meters == null || bundle == null || path == null) {
            return;
        }
        try {
            Verdict verdict = compare(bundle, path);
            Counter.builder(COUNTER)
                    .tag("outcome", verdict.outcome())
                    .tag("level", verdict.level() == null ? "none" : verdict.level())
                    .register(meters)
                    .increment();
            if ("disagree".equals(verdict.outcome())) {
                log.warn("allow-shadow disagreement level={} column={} row={} key={}",
                        verdict.level(), verdict.columnSpelling(), verdict.rowSpelling(),
                        bundle.keyId());
            }
        } catch (RuntimeException e) {
            Counter.builder(COUNTER).tag("outcome", "error").tag("level", "none")
                    .register(meters).increment();
            log.warn("allow-shadow comparison failed: {}", e.toString());
        }
    }

    public record Verdict(String outcome, String level, String columnSpelling, String rowSpelling) {
        static Verdict agree() {
            return new Verdict("agree", null, null, null);
        }
    }

    /** The tree-side composition plus its per-level verdicts - PUBLIC because the flip's
     *  decider composes exactly this (Arc D step 4): the shadow and the decider must be the
     *  same composition or the shadow proved nothing about what flipped. Pure; ignores the
     *  enabled flag. */
    public record Composition(PolicyComposer.Effective effective, List<Verdict> verdicts) {
        /** A projection gap somewhere on the path: the flip's fallback trigger. */
        public boolean hasGap() {
            return verdicts.stream().anyMatch(v -> "no_data".equals(v.outcome()));
        }

        Verdict worst() {
            Verdict worst = Verdict.agree();
            for (Verdict v : verdicts) {
                worst = worse(worst, v);
            }
            return worst;
        }
    }

    public Composition compose(IdentityBundle bundle, ScopePath path) {
        List<ScopeRef> rootFirst = new ArrayList<>(path.fromTargetToRoot());
        Collections.reverse(rootFirst);

        List<Verdict> verdicts = new ArrayList<>();
        List<PolicyValue> chain = new ArrayList<>();
        boolean emptyExplicit = false;   // 8.21: an empty EXPLICIT column, unfoldable, composes to deny-all
        for (ScopeRef ref : rootFirst) {
            PolicyValue scopeRow = rowAt(ref.id(), PolicySubject.SCOPE, null);
            AllowPolicy column = columnForScope(bundle, ref);
            verdicts.add(levelVerdict(levelName(ref), column, scopeRow));
            if (scopeRow != null) {
                chain.add(scopeRow);
            }
        }
        if (bundle.keyId() == null) {
            // an anonymous/config-synthesized key level has no stored credential BY DESIGN
            // (SecurityConfig.anonIdentity) - folded as a computed contribution like the user
            // level, never counted as a projection gap
            // Review finding 8.21: an EXPLICIT with an EMPTY set is deny-all, never "no opinion".
            // The tree cannot hold it as a row (PolicyValue refuses an empty set by design: absence
            // of a row is how the tree says no opinion), so it is not folded - it short-circuits the
            // composed result to empty below. Skipping it silently composed the whole catalog where
            // the column path denies everything.
            if (bundle.keyAllow() instanceof AllowPolicy.Explicit(Set<String> models) && models.isEmpty()) {
                emptyExplicit = true;
            }
            if (bundle.keyAllow() instanceof AllowPolicy.Explicit(Set<String> models)
                    && !models.isEmpty()) {
                chain.add(new PolicyValue(UUID.randomUUID(),
                        rootFirst.get(rootFirst.size() - 1).id(),
                        PolicySubject.CREDENTIAL, UUID.randomUUID(),
                        PolicyKey.ALLOWED_MODELS, models));
            }
        } else {
            PolicyValue credentialRow = credentialRowOn(rootFirst, bundle.keyId());
            verdicts.add(levelVerdict("key", bundle.keyAllow(), credentialRow));
            if (credentialRow != null) {
                chain.add(credentialRow);
            }
        }
        // the user level, computed from the same column both sides read - cannot disagree,
        // folded in so the COMPOSED comparison covers all four contributions
        if (bundle.userAllow() instanceof AllowPolicy.Explicit(Set<String> models)
                && bundle.userId() != null && models.isEmpty()) {
            emptyExplicit = true;   // 8.21, the same short-circuit for the user level
        }
        if (bundle.userAllow() instanceof AllowPolicy.Explicit(Set<String> models)
                && bundle.userId() != null && !models.isEmpty()) {
            chain.add(new PolicyValue(UUID.randomUUID(), rootFirst.get(rootFirst.size() - 1).id(),
                    PolicySubject.PRINCIPAL, bundle.userId(), PolicyKey.ALLOWED_MODELS, models));
        }
        PolicyComposer.Effective effective = PolicyComposer.intersect(chain);
        if (emptyExplicit) {
            // "empty is empty, never infinite" (AllowPolicy): nothing survives, and conflictEmpty is
            // the composer's own word for that. A row could never say it; the column can.
            effective = new PolicyComposer.Effective(Set.of(), effective.levels(),
                    effective.restricting(), true);
        }
        return new Composition(effective, List.copyOf(verdicts));
    }

    Verdict compare(IdentityBundle bundle, ScopePath path) {
        Composition composition = compose(bundle, path);
        Verdict worst = composition.worst();
        if (!"agree".equals(worst.outcome())) {
            return worst;
        }
        // per-level agreement should imply composed agreement; comparing the composed sets
        // anyway is the pin against this class's own blind spots
        Set<String> left = EffectiveAllowSetCalculator.rawIntersection(bundle);
        PolicyComposer.Effective right = composition.effective();
        boolean same = left == null ? right.unrestricted()
                : !right.unrestricted() && left.equals(right.value());
        return same ? Verdict.agree()
                : new Verdict("disagree", "composed", String.valueOf(left),
                        right.unrestricted() ? "unrestricted" : String.valueOf(right.value()));
    }

    private Verdict levelVerdict(String level, AllowPolicy column, PolicyValue row) {
        // 8.21: an empty EXPLICIT is an explicit column (no_data without a row, compared with one),
        // not an inherit - the emptiness guard here made it read as inherit.
        if (column instanceof AllowPolicy.Explicit(Set<String> models)) {
            if (row == null) {
                return new Verdict("no_data", level, String.valueOf(models), "absent");
            }
            return row.value().equals(models) ? Verdict.agree()
                    : new Verdict("disagree", level, String.valueOf(models),
                            String.valueOf(row.value()));
        }
        return row == null ? Verdict.agree()
                : new Verdict("disagree", level, "inherit", String.valueOf(row.value()));
    }

    private static Verdict worse(Verdict a, Verdict b) {
        return rank(b.outcome()) > rank(a.outcome()) ? b : a;
    }

    private static int rank(String outcome) {
        return switch (outcome) {
            case "disagree" -> 2;
            case "no_data" -> 1;
            default -> 0;
        };
    }

    /** The column that corresponds to a path scope: TENANT reads the org level, GROUP the app
     *  level, PLATFORM contributes nothing (there is no platform allow-list column). This
     *  mapping assumes the DERIVED path's shape (at most one GROUP, from the app id) - which
     *  is the only shape the request path produces today. Deeper stored paths arrive with the
     *  flip, where the tree decides and this shadow retires. */
    private static AllowPolicy columnForScope(IdentityBundle bundle, ScopeRef ref) {
        return switch (ref.kind()) {
            case TENANT -> bundle.orgAllow();
            case GROUP -> bundle.appAllow();
            case PLATFORM -> AllowPolicy.inherit();
        };
    }

    private static String levelName(ScopeRef ref) {
        return switch (ref.kind()) {
            case TENANT -> "org";
            case GROUP -> "app";
            case PLATFORM -> "platform";
        };
    }

    private PolicyValue rowAt(UUID scopeId, PolicySubject kind, UUID subjectId) {
        for (PolicyValue value : policies.at(scopeId)) {
            if (value.key() == PolicyKey.ALLOWED_MODELS && value.subjectKind() == kind
                    && java.util.Objects.equals(value.subjectId(), subjectId)) {
                return value;
            }
        }
        return null;
    }

    private PolicyValue credentialRowOn(List<ScopeRef> rootFirst, UUID keyId) {
        if (keyId == null) {
            return null;
        }
        for (ScopeRef ref : rootFirst) {
            PolicyValue row = rowAt(ref.id(), PolicySubject.CREDENTIAL, keyId);
            if (row != null) {
                return row;
            }
        }
        return null;
    }
}
