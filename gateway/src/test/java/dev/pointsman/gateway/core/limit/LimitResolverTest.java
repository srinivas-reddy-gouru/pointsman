package dev.pointsman.gateway.core.limit;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The resolver's pins: walk the path, collect the rules, compose by IDENTITY (amount + window +
 * applies_when + count_by names and resolved values), produce the counter set. Nothing enforces.
 *
 * <p>The two load-bearing rulings, each with the mutation that would break it named in its pin:
 * count_by SCOPE resolves to the RULE'S OWN scope (resolve it to the request's leaf and a company
 * overspends by the number of its teams), and identical identities COMPOSE tightest-wins while
 * everything else STACKS (drop the composition and a person gets every scope's allowance
 * separately).
 */
class LimitResolverTest {

    private static final UUID ROOT = UUID.randomUUID();
    private static final UUID ORG_SCOPE = UUID.randomUUID();
    private static final UUID APP_SCOPE = UUID.randomUUID();

    private static final ScopePath FULL_PATH = new ScopePath(List.of(
            new ScopeRef(APP_SCOPE, ScopeRef.Kind.GROUP),
            new ScopeRef(ORG_SCOPE, ScopeRef.Kind.TENANT),
            new ScopeRef(ROOT, ScopeRef.Kind.PLATFORM)));
    private static final ScopePath ORG_PATH = new ScopePath(List.of(
            new ScopeRef(ORG_SCOPE, ScopeRef.Kind.TENANT),
            new ScopeRef(ROOT, ScopeRef.Kind.PLATFORM)));
    private static final ScopePath ROOT_PATH = new ScopePath(List.of(
            new ScopeRef(ROOT, ScopeRef.Kind.PLATFORM)));

    private static LimitWindow rollingMinute() {
        return new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null);
    }

    /** The cost fixtures' windows since the cost-calendar guard: a budget meters a calendar
     *  period, so the per-person cost rules here ride calendar day (and week, where the
     *  two-windows premise needs a second one). */
    private static LimitWindow calendarDay() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.DAY,
                new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, null));
    }

    private static LimitWindow calendarWeek() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.WEEK,
                new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1));
    }

    private static LimitWindow calendarMonth() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1));
    }

    private static LimitRule rule(UUID scope, Map<LimitAttribute, String> appliesWhen,
                                  List<LimitAttribute> countBy, LimitAmount amount,
                                  String budget, LimitWindow window) {
        return new LimitRule(UUID.randomUUID(), scope, appliesWhen, countBy, amount,
                new BigDecimal(budget), window, LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private static Function<UUID, List<LimitRule>> rules(LimitRule... all) {
        return scope -> java.util.Arrays.stream(all)
                .filter(r -> r.scopeId().equals(scope)).toList();
    }

    private static LimitCounter only(List<LimitCounter> counters, LimitAmount amount) {
        List<LimitCounter> matching = counters.stream()
                .filter(c -> c.identity().amount() == amount).toList();
        assertThat(matching).hasSize(1);
        return matching.get(0);
    }

    // ── the projected rules resolve to today's counter set ──────────────────────

    @Test
    @DisplayName("the projected shapes resolve to the counters the current engine keeps - per level, per person, per credential")
    void projectedRulesResolveToTodaysCounters() {
        UUID userId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        // exactly V31's output shapes: shared org rpm, shared app tpm, principal-pinned user
        // rule at the org, credential-pinned key rule at the app scope
        LimitRule orgRpm = rule(ORG_SCOPE, Map.of(), List.of(), LimitAmount.REQUESTS, "100", rollingMinute());
        LimitRule appTpm = rule(APP_SCOPE, Map.of(), List.of(), LimitAmount.TOKENS, "50000", rollingMinute());
        LimitRule userRule = new LimitRule(UUID.randomUUID(), ORG_SCOPE,
                Map.of(LimitAttribute.PRINCIPAL, userId.toString()), List.of(LimitAttribute.PRINCIPAL),
                LimitAmount.COST, new BigDecimal("25"), calendarMonth(),
                LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
        LimitRule keyRule = new LimitRule(UUID.randomUUID(), APP_SCOPE,
                Map.of(LimitAttribute.CREDENTIAL, keyId.toString()), List.of(LimitAttribute.CREDENTIAL),
                LimitAmount.REQUESTS, new BigDecimal("5"), rollingMinute(),
                LimitAction.BLOCK, LimitAttribute.CREDENTIAL, null);
        Function<UUID, List<LimitRule>> source = rules(orgRpm, appTpm, userRule, keyRule);
        Map<LimitAttribute, String> attrs = Map.of(
                LimitAttribute.PRINCIPAL, userId.toString(),
                LimitAttribute.CREDENTIAL, keyId.toString());

        List<LimitCounter> counters = LimitResolver.resolve(FULL_PATH, attrs, source);

        assertThat(counters).as("one counter per level plus the person and the credential - "
                + "the set the engine keeps today").hasSize(4);
        assertThat(only(counters, LimitAmount.TOKENS).identity().countByResolved())
                .as("the app's shared counter is the APP's")
                .isEqualTo(Map.of(LimitAttribute.SCOPE, APP_SCOPE.toString()));
        assertThat(only(counters, LimitAmount.COST).identity().countByResolved())
                .as("the person's counter follows the person")
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, userId.toString()));

        // an org-only credential sees only the org's rules; a rootless one sees none of these
        assertThat(LimitResolver.resolve(ORG_PATH, attrs, source))
                .extracting(c -> c.identity().amount())
                .as("org-only credential: the org's shared rule and the user's rule")
                .containsExactlyInAnyOrder(LimitAmount.REQUESTS, LimitAmount.COST);
        assertThat(LimitResolver.resolve(ROOT_PATH, attrs, source))
                .as("a credential under neither org nor app resolves none of their rules")
                .isEmpty();
    }

    // ── the composition ruling, both directions ─────────────────────────────────

    @Test
    @DisplayName("two rules at different scopes counting by scope are TWO counters - a company budget aggregates, a team budget is the team's")
    void scopeCountersAggregateAtTheRuleOwnScope() {
        LimitRule company = rule(ORG_SCOPE, Map.of(), List.of(LimitAttribute.SCOPE),
                LimitAmount.COST, "20000", calendarMonth());
        LimitRule team = rule(APP_SCOPE, Map.of(), List.of(LimitAttribute.SCOPE),
                LimitAmount.COST, "4000", calendarMonth());

        List<LimitCounter> counters = LimitResolver.resolve(FULL_PATH, Map.of(), rules(company, team));

        assertThat(counters).as("different resolved scope values: both stack, both checked").hasSize(2);
        assertThat(counters).extracting(c -> c.identity().countByResolved().get(LimitAttribute.SCOPE))
                .as("each counter aggregates at ITS RULE'S OWN scope - resolved to the request's "
                        + "leaf instead, the company rule would collapse into the team's and four "
                        + "teams could spend four times the company ceiling")
                .containsExactlyInAnyOrder(ORG_SCOPE.toString(), APP_SCOPE.toString());
        assertThat(counters).extracting(LimitCounter::budget)
                .containsExactlyInAnyOrder(new BigDecimal("20000.000000"), new BigDecimal("4000.000000"));
    }

    @Test
    @DisplayName("two scopes' per-person rules resolve ONE identity - they compose, and the person gets the tighter budget")
    void perPersonRulesComposeTightestWins() {
        // Both BLOCK: the action is part of the identity since the engine reads actions, so this
        // pin composes two rules of the SAME action (its original WARN fixture would stack now -
        // that case is pinned separately below).
        String person = UUID.randomUUID().toString();
        LimitRule companyPerPerson = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("1000"),
                calendarDay(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
        LimitRule teamPerPerson = new LimitRule(UUID.randomUUID(), APP_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("300"),
                calendarDay(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);

        List<LimitCounter> counters = LimitResolver.resolve(FULL_PATH,
                Map.of(LimitAttribute.PRINCIPAL, person), rules(companyPerPerson, teamPerPerson));

        assertThat(counters).as("same identity - one counter, not one per scope").hasSize(1);
        assertThat(counters.get(0).budget())
                .as("tightest wins").isEqualTo(new BigDecimal("300.000000"));
        assertThat(counters.get(0).ruleId())
                .as("the tighter rule wins WHOLESALE - its duration, applies-to and provenance "
                        + "ride with its budget")
                .isEqualTo(teamPerPerson.id());
    }

    @Test
    @DisplayName("a WARN rule and a BLOCK rule over the same traffic are TWO counters - an alarm and a wall never compose")
    void warnAndBlockOverTheSameTrafficAreTwoCounters() {
        // the field's soft tier: warn at a LOWER number, block at a HIGHER one. Were the action
        // outside the identity, these would compose and tightest-wins would keep the warn and
        // discard the block - the only rule that refuses would never fire.
        LimitRule warnLow = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(), List.of(),
                LimitAmount.REQUESTS, new BigDecimal("100"), rollingMinute(),
                LimitAction.WARN, LimitAttribute.SCOPE, null);
        LimitRule blockHigh = rule(ORG_SCOPE, Map.of(), List.of(),
                LimitAmount.REQUESTS, "200", rollingMinute());

        List<LimitCounter> counters =
                LimitResolver.resolve(FULL_PATH, Map.of(), rules(warnLow, blockHigh));

        assertThat(counters).as("different actions are different counters, both standing").hasSize(2);
        assertThat(counters).extracting(LimitCounter::action)
                .containsExactlyInAnyOrder(LimitAction.WARN, LimitAction.BLOCK);
    }

    @Test
    @DisplayName("EVERY PERSON INDIVIDUALLY: one rule counting by principal, naming nobody - each person resolves their OWN counter, a newcomer included")
    void everyPersonIndividuallyGetsTheirOwnCounter() {
        // the capability shape: count_by [principal] with NO applies_when naming one. The
        // migration's shape (applies_when pinning a principal) is pinned above in
        // projectedRulesResolveToTodaysCounters - these are DIFFERENT rules.
        LimitRule perPerson = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("300"),
                calendarMonth(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
        String personA = UUID.randomUUID().toString();
        String personB = UUID.randomUUID().toString();

        List<LimitCounter> forA = LimitResolver.resolve(FULL_PATH,
                Map.of(LimitAttribute.PRINCIPAL, personA), rules(perPerson));
        List<LimitCounter> forB = LimitResolver.resolve(FULL_PATH,
                Map.of(LimitAttribute.PRINCIPAL, personB), rules(perPerson));

        assertThat(forA).hasSize(1);
        assertThat(forA.get(0).identity().countByResolved())
                .as("the counter follows THE PERSON - counted by the scope instead, everyone "
                        + "would share one bucket and one person could exhaust it for all")
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, personA));
        assertThat(forB.get(0).identity().countByResolved())
                .as("a person the rule has never seen resolves their own counter - no rule edit")
                .isEqualTo(Map.of(LimitAttribute.PRINCIPAL, personB));
        assertThat(forA.get(0).identity()).isNotEqualTo(forB.get(0).identity());
    }

    @Test
    @DisplayName("a per-person rule and a scope-wide rule at the SAME scope STACK - a team's total and each person's share are different constraints")
    void perPersonAndScopeWideRulesStack() {
        String person = UUID.randomUUID().toString();
        LimitRule perPerson = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("300"),
                calendarMonth(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
        LimitRule scopeWide = rule(ORG_SCOPE, Map.of(), List.of(LimitAttribute.SCOPE),
                LimitAmount.COST, "5000", calendarMonth());

        List<LimitCounter> counters = LimitResolver.resolve(FULL_PATH,
                Map.of(LimitAttribute.PRINCIPAL, person), rules(perPerson, scopeWide));

        assertThat(counters).as("both constraints stand, both are checked").hasSize(2);
        assertThat(counters).extracting(c -> c.identity().countByResolved())
                .containsExactlyInAnyOrder(
                        Map.of(LimitAttribute.PRINCIPAL, person),
                        Map.of(LimitAttribute.SCOPE, ORG_SCOPE.toString()));
    }

    @Test
    @DisplayName("different windows STACK - a daily and a weekly limit both apply, never merging")
    void differentWindowsStack() {
        String person = UUID.randomUUID().toString();
        LimitRule daily = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("300"),
                calendarDay(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);
        LimitRule weekly = new LimitRule(UUID.randomUUID(), ORG_SCOPE, Map.of(),
                List.of(LimitAttribute.PRINCIPAL), LimitAmount.COST, new BigDecimal("1000"),
                calendarWeek(), LimitAction.BLOCK, LimitAttribute.PRINCIPAL, null);

        assertThat(LimitResolver.resolve(FULL_PATH, Map.of(LimitAttribute.PRINCIPAL, person),
                rules(daily, weekly)))
                .as("different keys are independent counters and both must pass")
                .hasSize(2);
    }

    // ── the two absent-attribute rulings ────────────────────────────────────────

    @Test
    @DisplayName("applies_when naming an attribute the request does not carry DOES NOT MATCH - the safe direction, explicitly")
    void appliesWhenAbsentAttributeDoesNotMatch() {
        LimitRule sessionRule = rule(ORG_SCOPE,
                Map.of(LimitAttribute.SESSION, "sess-1"), List.of(),
                LimitAmount.REQUESTS, "10", rollingMinute());
        LimitRule modelRule = rule(ORG_SCOPE,
                Map.of(LimitAttribute.MODEL, "gpt-4o"), List.of(),
                LimitAmount.REQUESTS, "20", rollingMinute());

        // no session attribute, model carried but different: neither matches
        assertThat(LimitResolver.resolve(FULL_PATH, Map.of(LimitAttribute.MODEL, "gpt-4o-mini"),
                rules(sessionRule, modelRule))).isEmpty();

        // the model matching is plain equality when carried
        assertThat(LimitResolver.resolve(FULL_PATH, Map.of(LimitAttribute.MODEL, "gpt-4o"),
                rules(sessionRule, modelRule))).hasSize(1);
    }

    @Test
    @DisplayName("count_by naming an attribute the request does not carry SKIPS the rule - no invented bucket")
    void countByAbsentAttributeSkipsTheRule() {
        LimitRule perSession = rule(ORG_SCOPE, Map.of(), List.of(LimitAttribute.SESSION),
                LimitAmount.REQUESTS, "10", rollingMinute());

        assertThat(LimitResolver.resolve(FULL_PATH, Map.of(), rules(perSession)))
                .as("a request with no session has no honest bucket under a per-session rule - "
                        + "inventing one would silently merge unrelated traffic")
                .isEmpty();

        assertThat(LimitResolver.resolve(FULL_PATH, Map.of(LimitAttribute.SESSION, "sess-9"),
                rules(perSession)))
                .as("carried, it buckets normally")
                .hasSize(1);
    }
    // ── the endpoint attribute: which door, carried by every request ─────────────

    private static Map<LimitAttribute, String> chatRequest() {
        return Map.of(LimitAttribute.ENDPOINT, RequestEndpoint.CHAT_COMPLETIONS.wireName(),
                LimitAttribute.CREDENTIAL, "key-1");
    }

    private static Map<LimitAttribute, String> embeddingsRequest() {
        return Map.of(LimitAttribute.ENDPOINT, RequestEndpoint.EMBEDDINGS.wireName(),
                LimitAttribute.CREDENTIAL, "key-1");
    }

    @Test
    @DisplayName("a rule with applies_when endpoint=embeddings does not govern a chat request, and governs an embeddings one")
    void anEndpointQualifiedRuleGovernsOnlyItsEndpoint() {
        LimitRule embeddingsOnly = rule(ORG_SCOPE,
                Map.of(LimitAttribute.ENDPOINT, RequestEndpoint.EMBEDDINGS.wireName()),
                List.of(), LimitAmount.REQUESTS, "10", rollingMinute());
        Function<UUID, List<LimitRule>> source = rules(embeddingsOnly);

        assertThat(LimitResolver.resolve(ORG_PATH, chatRequest(), source))
                .as("the rule names a door this request did not come through")
                .isEmpty();
        assertThat(LimitResolver.resolve(ORG_PATH, embeddingsRequest(), source))
                .as("the same rule binds the request that came through that door")
                .hasSize(1);
    }

    @Test
    @DisplayName("count_by [endpoint] buckets the two endpoints into separate counters")
    void countByEndpointBucketsTheEndpointsApart() {
        LimitRule perEndpoint = rule(ORG_SCOPE, Map.of(), List.of(LimitAttribute.ENDPOINT),
                LimitAmount.REQUESTS, "10", rollingMinute());
        Function<UUID, List<LimitRule>> source = rules(perEndpoint);

        LimitCounter chat = only(LimitResolver.resolve(ORG_PATH, chatRequest(), source), LimitAmount.REQUESTS);
        LimitCounter vectors = only(LimitResolver.resolve(ORG_PATH, embeddingsRequest(), source), LimitAmount.REQUESTS);

        assertThat(chat.identity().countByResolved())
                .containsEntry(LimitAttribute.ENDPOINT, "chat.completions");
        assertThat(vectors.identity().countByResolved())
                .containsEntry(LimitAttribute.ENDPOINT, "embeddings");
        assertThat(chat.identity()).as("two identities, two counters - one rule").isNotEqualTo(vectors.identity());
    }

    @Test
    @DisplayName("NO EXISTING COUNTER RE-KEYS: a rule that does not name endpoint resolves the identical identity with the attribute carried")
    void aRuleThatDoesNotNameEndpointKeepsItsIdentity() {
        // A changed key abandons the balance a counter already holds, as silently as a changed
        // window would start a fresh counter. So the request carrying ENDPOINT must resolve every
        // pre-existing rule shape to the identity it had when the request did not carry it.
        LimitRule shared = rule(ORG_SCOPE, Map.of(), List.of(), LimitAmount.REQUESTS, "100", rollingMinute());
        LimitRule perPerson = rule(ORG_SCOPE, Map.of(), List.of(LimitAttribute.PRINCIPAL),
                LimitAmount.COST, "25", calendarMonth());
        LimitRule keyPinned = new LimitRule(UUID.randomUUID(), ORG_SCOPE,
                Map.of(LimitAttribute.CREDENTIAL, "key-1"), List.of(LimitAttribute.CREDENTIAL),
                LimitAmount.TOKENS, new BigDecimal("5000"), rollingMinute(),
                LimitAction.BLOCK, LimitAttribute.CREDENTIAL, null);
        Function<UUID, List<LimitRule>> source = rules(shared, perPerson, keyPinned);
        Map<LimitAttribute, String> before = Map.of(
                LimitAttribute.PRINCIPAL, "person-1", LimitAttribute.CREDENTIAL, "key-1");
        Map<LimitAttribute, String> after = Map.of(
                LimitAttribute.ENDPOINT, RequestEndpoint.CHAT_COMPLETIONS.wireName(),
                LimitAttribute.PRINCIPAL, "person-1", LimitAttribute.CREDENTIAL, "key-1");

        List<CounterIdentity> withoutEndpoint = LimitResolver.resolve(ORG_PATH, before, source)
                .stream().map(LimitCounter::identity).toList();
        List<CounterIdentity> withEndpoint = LimitResolver.resolve(ORG_PATH, after, source)
                .stream().map(LimitCounter::identity).toList();

        assertThat(withEndpoint).hasSize(3).containsExactlyInAnyOrderElementsOf(withoutEndpoint);
        assertThat(withEndpoint).allSatisfy(identity -> assertThat(identity.countByResolved())
                .as("the qualifier is built from count_by alone, so ENDPOINT never enters an unqualified key")
                .doesNotContainKey(LimitAttribute.ENDPOINT));
    }
}
