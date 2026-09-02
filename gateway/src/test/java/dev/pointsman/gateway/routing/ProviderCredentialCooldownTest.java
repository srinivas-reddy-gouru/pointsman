package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.exception.RateLimitException;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc G phase 3: the two-sided change. The cooldown WRITE re-keys to the member that served, and
 * the two READERS change MEANING - from "is this deployment cooled" to "does this deployment have
 * any live member".
 *
 * <p>Both sides move together or neither does. With only the write re-keyed, cooldowns land on
 * members while the readers look for deployments, so either nothing is ever excluded or one 429
 * still removes the whole provider. The first test here is the one that fails before the fix.
 */
class ProviderCredentialCooldownTest {

    private static final UUID PRIMARY = UUID.randomUUID();
    private static final UUID SECOND = UUID.randomUUID();

    private static final RouteCandidate DEEPSEEK = RouteCandidate.of("deepseek", "deepseek-chat");
    private static final RouteCandidate OPENAI = RouteCandidate.of("openai", "gpt-4o-mini");

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);

    /** A snapshot in which deepseek holds TWO outbound keys and openai holds one. */
    private static RegistrySnapshot twoKeySnapshot() {
        RegistrySnapshot.ProviderEntry deepseek = new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true,
                List.of(RegistrySnapshot.ProviderCredential.primary(PRIMARY, "env:HOME", true),
                        new RegistrySnapshot.ProviderCredential(
                                SECOND, "second", "env:PATH", true, true)));
        RegistrySnapshot.ProviderEntry openai = new RegistrySnapshot.ProviderEntry(
                "openai", "openai_compatible", "https://api.openai.com",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true,
                List.of(RegistrySnapshot.ProviderCredential.primary(
                        UUID.randomUUID(), "env:HOME", true)));
        return new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(),
                Map.of("deepseek", deepseek, "openai", openai));
    }

    private ProviderCredentialPool pool(RegistrySnapshot snapshot) {
        return new ProviderCredentialPool(cooldown, () -> snapshot, null, new SimpleMeterRegistry());
    }

    private HealthFilter filterOver(RegistrySnapshot snapshot) {
        return new HealthFilter(breakers, cooldown, pool(snapshot));
    }

    private static RouteContext context() {
        ChatCompletionRequest request = new ChatCompletionRequest("group",
                List.of(new ChatMessage("user", "hello")), null, null, false);
        return new RouteContext(request, "group", null, null);
    }

    /**
     * M-SIBLING-CREDENTIAL-SURVIVES-A-429. The arc's whole reason for existing.
     *
     * <p>A deployment with two members takes a 429 on member A. Member B is untouched - a
     * different key, quite possibly a different account - so it must still be selectable and the
     * deployment must still be a candidate. Before this change, cooling {@code deepseek:deepseek-chat}
     * removed the deployment from the candidate set entirely and the fresh key sat idle.
     */
    @Test
    void M_SIBLING_CREDENTIAL_SURVIVES_A_429() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool = pool(snapshot);

        // The 429 is attributed to the member that actually served, not to the deployment.
        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", PRIMARY));

        // The sibling is still selectable...
        assertThat(pool.select(DEEPSEEK, 1))
                .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(SECOND));
        // ...and the deployment is still a candidate.
        assertThat(filterOver(snapshot).apply(List.of(DEEPSEEK, OPENAI), context()))
                .contains(DEEPSEEK);
    }

    /**
     * M-A-429-ON-ONE-CREDENTIAL-MUST-NOT-EXCLUDE-A-SIBLING. The founding claim of pools, checked
     * at the door nobody checked: the PROVIDER breaker. Arc G re-keyed the cooldown to the member
     * and changed both its readers, but the breaker still recorded a 429 as a failure, so one
     * always-429 key opened the whole provider on its fifth recorded call and the healthy sibling
     * sat idle for ten seconds - observed live, the exact failure the arc was built to remove.
     *
     * <p>The breaker here is built exactly as {@code ModelRouter.breakerFor} builds a row-backed
     * one (the default config through {@code retryableOnly}), so the test fails before the fix.
     */
    @Test
    void M_A_429_ON_ONE_CREDENTIAL_MUST_NOT_EXCLUDE_A_SIBLING() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool = pool(snapshot);
        io.github.resilience4j.circuitbreaker.CircuitBreaker breaker = breakers.circuitBreaker(
                "deepseek", BreakerRecordingConfig.retryableOnly(smallWindow()));

        // Five 429s on the PRIMARY key, each cooling that member, as the router would.
        for (int i = 0; i < 5; i++) {
            recordFailure(breaker, new RateLimitException("deepseek", "deepseek-chat", null));
        }
        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", PRIMARY));

        assertThat(breaker.getState())
                .as("a rate limit is the key's condition, never the provider's health")
                .isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED);
        assertThat(pool.select(DEEPSEEK, 1))
                .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(SECOND));
        assertThat(filterOver(snapshot).apply(List.of(DEEPSEEK, OPENAI), context()))
                .contains(DEEPSEEK);
    }

    /**
     * M-A-GENUINE-OUTAGE-STILL-OPENS-THE-BREAKER. The inverse, and where the fix above would most
     * easily go wrong: it would be easy to keep the sibling by weakening the breaker generally.
     * Five upstream 5xx on a provider with two perfectly live keys must still open its breaker
     * and remove the deployment - the breaker exists for down, and both keys are down together.
     */
    @Test
    void M_A_GENUINE_OUTAGE_STILL_OPENS_THE_BREAKER() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        io.github.resilience4j.circuitbreaker.CircuitBreaker breaker = breakers.circuitBreaker(
                "deepseek", BreakerRecordingConfig.retryableOnly(smallWindow()));

        for (int i = 0; i < 5; i++) {
            recordFailure(breaker, new dev.pointsman.gateway.exception.BadGatewayException(
                    "deepseek", "deepseek-chat", null));
        }

        assertThat(breaker.getState())
                .isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);
        assertThat(filterOver(snapshot).apply(List.of(DEEPSEEK, OPENAI), context()))
                .containsExactly(OPENAI);
    }

    /**
     * M-THE-FILTERS-FIRST-LOOK-MUST-NOT-CREATE-A-BREAKER-WITHOUT-THE-RULE. The fourth instance of
     * the configs.default shape, found live the day after the recording fix shipped: the health
     * filter and the ladder look a provider's breaker up BY NAME, and a by-name lookup on a
     * registry CREATES the breaker with the registry default when none exists. For a row-backed
     * provider that lookup runs before the router's first call, so the router's creation-with-
     * predicate found an existing breaker and was ignored - the predicate never attached, and a
     * pool of one that always answered 429 opened its breaker on the fifth recorded call exactly
     * as before the fix. Whoever looks first must create with the rule.
     */
    @Test
    void M_THE_FILTERS_FIRST_LOOK_MUST_NOT_CREATE_A_BREAKER_WITHOUT_THE_RULE() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry fresh =
                io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults();

        // The filter looks first, as it does on every request.
        new HealthFilter(fresh, cooldown, pool(snapshot)).apply(List.of(DEEPSEEK, OPENAI), context());

        io.github.resilience4j.circuitbreaker.CircuitBreaker created = fresh.circuitBreaker("deepseek");
        assertThat(created.getCircuitBreakerConfig().getRecordExceptionPredicate()
                .test(new RateLimitException("deepseek", "deepseek-chat", null)))
                .as("the breaker the filter's look created must already carry the recording rule")
                .isFalse();
    }

    private static io.github.resilience4j.circuitbreaker.CircuitBreakerConfig smallWindow() {
        return io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                .slidingWindowSize(5).minimumNumberOfCalls(5).failureRateThreshold(50f).build();
    }

    private static void recordFailure(io.github.resilience4j.circuitbreaker.CircuitBreaker breaker,
                                      RuntimeException toThrow) {
        try {
            breaker.executeSupplier(() -> { throw toThrow; });
        } catch (RuntimeException expected) {
            // the call failed; only the breaker's bookkeeping is under test
        }
    }

    /**
     * M-EXHAUSTED-POOL-EXCLUDES-THE-DEPLOYMENT. The inverse, and the one that keeps the fix
     * honest: it would be easy to make the sibling case pass by weakening exclusion into a no-op.
     * Cool EVERY member and the deployment must leave the candidate set exactly as it does today.
     */
    @Test
    void M_EXHAUSTED_POOL_EXCLUDES_THE_DEPLOYMENT() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool = pool(snapshot);

        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", PRIMARY));
        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", SECOND));

        assertThat(pool.select(DEEPSEEK, 1)).isEmpty();
        assertThat(filterOver(snapshot).apply(List.of(DEEPSEEK, OPENAI), context()))
                .containsExactly(OPENAI);
    }

    /**
     * M-POOL-OF-ONE-COOLS-EXACTLY-AS-TODAY. A single-member deployment, cooled, still leaves the
     * candidate set. This is the regression the sibling fix could most easily cause, so it is
     * pinned beside it rather than trusted.
     */
    @Test
    void M_POOL_OF_ONE_COOLS_EXACTLY_AS_TODAY() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool = pool(snapshot);

        pool.cooldown(OPENAI.id(), memberOf(snapshot, "openai", null));

        assertThat(pool.select(OPENAI, 1)).isEmpty();
        assertThat(filterOver(snapshot).apply(List.of(DEEPSEEK, OPENAI), context()))
                .containsExactly(DEEPSEEK);
    }

    /**
     * M-NO-POOL-IS-TODAYS-DEPLOYMENT-COOLDOWN. A provider that expresses no credentials at all -
     * the three code-backed vendors, and every unit fixture with no registry - must keep the
     * deployment-keyed cooldown byte-identically. Without this the empty pool would read as "no
     * live member" and exclude openai, anthropic and ollama permanently.
     */
    @Test
    void M_NO_POOL_IS_TODAYS_DEPLOYMENT_COOLDOWN() {
        RegistrySnapshot.ProviderEntry codeBacked = new RegistrySnapshot.ProviderEntry(
                "anthropic", "anthropic", null, Map.of(), Map.of(), 30_000, true, null, true,
                List.of());
        RegistrySnapshot snapshot = new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(),
                Map.of("anthropic", codeBacked));
        RouteCandidate claude = RouteCandidate.of("anthropic", "claude-haiku-4-5");
        ProviderCredentialPool pool = pool(snapshot);

        assertThat(pool.available(claude)).isTrue();
        assertThat(pool.select(claude, 1)).isEmpty();          // nothing to select BETWEEN

        pool.cooldown(claude.id(), null);                      // the legacy deployment-keyed write
        assertThat(cooldown.isOnCooldown(claude.id())).isTrue();
        assertThat(pool.available(claude)).isFalse();
        assertThat(filterOver(snapshot).apply(List.of(claude), context()))
                .as("all candidates unavailable degrades to the full list, as it always did")
                .containsExactly(claude);
    }

    /**
     * M-ROUND-ROBIN-SPREADS-ACROSS-MEMBERS. The tiebreak is load-bearing rather than decoration:
     * with no per-member limit declared the availability check returns true by design, so a purely
     * capacity-aware rule would degenerate to "always the first member" and hammer one key while
     * the others idle.
     */
    @Test
    void M_ROUND_ROBIN_SPREADS_ACROSS_MEMBERS() {
        ProviderCredentialPool pool = pool(twoKeySnapshot());

        List<UUID> picked = java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> pool.select(DEEPSEEK, 1).orElseThrow().id())
                .toList();

        assertThat(picked).containsOnly(PRIMARY, SECOND);
        assertThat(picked.stream().filter(PRIMARY::equals).count()).isEqualTo(3);
        assertThat(picked.stream().filter(SECOND::equals).count()).isEqualTo(3);
    }

    /**
     * M-COOLDOWN-KEY-IS-ONE-DERIVATION. Writer and reader must derive the same key or the arc is
     * silently inert - cooldowns landing on members while readers look for deployments. Pinned by
     * asserting the write is visible through the raw cache under the derivation the pool exposes,
     * and that a sibling's key is a DIFFERENT one.
     */
    @Test
    void M_COOLDOWN_KEY_IS_ONE_DERIVATION() {
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool = pool(snapshot);
        var primary = memberOf(snapshot, "deepseek", PRIMARY);
        var second = memberOf(snapshot, "deepseek", SECOND);

        pool.cooldown(DEEPSEEK.id(), primary);

        assertThat(cooldown.isOnCooldown(ProviderCredentialPool.cooldownKey(DEEPSEEK.id(), primary)))
                .isTrue();
        assertThat(cooldown.isOnCooldown(ProviderCredentialPool.cooldownKey(DEEPSEEK.id(), second)))
                .isFalse();
        assertThat(cooldown.isOnCooldown(DEEPSEEK.id()))
                .as("a member cooldown must NOT masquerade as the deployment's own")
                .isFalse();
    }

    /**
     * M-CAPACITY-SURFACE-NOT-BELIEF-SURFACE. The ruling's visibility obligation, and its
     * boundary. Credential health is reported on capacity meters - a per-member counter and a
     * live-versus-total pair of gauges - and NOT on the belief surface, which answers what the
     * router believes about answer quality. A cooled key is capacity, and nothing here may reach
     * a posterior.
     */
    @Test
    void M_CAPACITY_SURFACE_NOT_BELIEF_SURFACE() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        RegistrySnapshot snapshot = twoKeySnapshot();
        ProviderCredentialPool pool =
                new ProviderCredentialPool(cooldown, () -> snapshot, null, meters);

        pool.select(DEEPSEEK, 1);                                      // registers the gauges
        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", PRIMARY));
        pool.select(DEEPSEEK, 1);

        assertThat(meters.find("pointsman.provider_credential.cooled")
                .tag("credential", PRIMARY.toString()).counter()).isNotNull();
        assertThat(meters.find("pointsman.provider_credential.total")
                .tag("deployment", DEEPSEEK.id()).gauge().value()).isEqualTo(2.0);
        assertThat(meters.find("pointsman.provider_credential.live")
                .tag("deployment", DEEPSEEK.id()).gauge().value()).isEqualTo(1.0);

        // The boundary: nothing credential-shaped is published under the bandit's namespace.
        assertThat(meters.getMeters().stream()
                .map(m -> m.getId().getName())
                .filter(n -> n.startsWith("gateway.bandit")))
                .as("credential health is capacity and must never appear on a belief surface")
                .isEmpty();
    }

    /**
     * M-LAST-MEMBER-WARNS-ON-TRANSITION. The signal nothing currently emits, and the one that
     * turns "throughput fell" into "you are one key from an outage". State-change-loud: once on
     * entering the last-live-member state, once on recovering, never per request.
     */
    @Test
    void M_LAST_MEMBER_WARNS_ON_TRANSITION() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(ProviderCredentialPool.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RegistrySnapshot snapshot = twoKeySnapshot();
            ProviderCredentialPool pool = pool(snapshot);

            pool.select(DEEPSEEK, 1);
            assertThat(warnings(appender)).isEmpty();          // two live keys: nothing to say

            pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, "deepseek", PRIMARY));
            pool.select(DEEPSEEK, 1);
            pool.select(DEEPSEEK, 1);
            pool.select(DEEPSEEK, 1);

            assertThat(warnings(appender))
                    .as("once on the transition, never once per request")
                    .hasSize(1);
            assertThat(warnings(appender).get(0)).contains("LAST live key");
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static List<String> warnings(
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> a) {
        return a.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
    }

    /**
     * M-UNADDRESSABLE-MEMBER-IS-NOT-A-MEMBER. The YAML seed builds provider entries through the
     * pre-pool constructor, which composes a primary with no row to take an id from. Everything
     * here needs to NAME a member - the cooldown key, the metric tag, the cache entry - so one
     * that cannot be named is not a member, and the deployment falls back to today's behaviour.
     * Without this the router NPE'd on every seed-backed request, which is how it was found.
     */
    @Test
    void M_UNADDRESSABLE_MEMBER_IS_NOT_A_MEMBER() {
        RegistrySnapshot.ProviderEntry seeded = new RegistrySnapshot.ProviderEntry(
                "seedvendor", "openai_compatible", "https://example.invalid",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true);   // pre-pool ctor: null id
        RegistrySnapshot snapshot = new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(),
                Map.of("seedvendor", seeded));
        RouteCandidate seedCandidate = RouteCandidate.of("seedvendor", "m1");
        ProviderCredentialPool pool = pool(snapshot);

        assertThat(seeded.providerCredentials()).hasSize(1);          // the entry still carries it
        assertThat(pool.select(seedCandidate, 1)).isEmpty();          // but it is not selectable
        assertThat(pool.available(seedCandidate)).isTrue();

        pool.cooldown(seedCandidate.id(), null);
        assertThat(pool.available(seedCandidate)).isFalse();          // deployment-keyed, as before
    }

    private static RegistrySnapshot.ProviderCredential memberOf(
            RegistrySnapshot snapshot, String provider, UUID id) {
        List<RegistrySnapshot.ProviderCredential> pool =
                snapshot.providers().get(provider).providerCredentials();
        return id == null ? pool.get(0) : pool.stream()
                .filter(m -> m.id().equals(id)).findFirst().orElseThrow();
    }
}
