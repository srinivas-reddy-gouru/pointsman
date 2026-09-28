package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import dev.pointsman.gateway.identity.IdentityAdminService.IssuedKey;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The <b>parent→child invalidation fan-out</b>, two instances, both directions — the test the single-sha
 * revoke proof does not cover. Instance B caches ACTIVE bundles for two keys under one org (one issued via
 * a user — its {@code org_id} present only by D3 copy — one directly under the org). Suspending the org
 * through {@link IdentityAdminService} on "instance A" must make <b>both</b> keys resolve inactive on B
 * within pub/sub latency; reactivating must make both resolve active again — the direction that's easy to
 * forget, since B is now caching the <em>inactive</em> bundle just as stubbornly.
 *
 * <p>B's L1 TTL is <b>5 minutes</b>, so a flip observed within the 3-second await can only be the push
 * (enumeration → L2 DEL + per-sha publish → B's listener evicts), never TTL expiry. The test method runs
 * without a wrapping transaction ({@code NOT_SUPPORTED}) so every service write really commits — the
 * invalidation fires against committed truth, exactly as in production.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class IdentityFanOutTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired ApiKeyRepository apiKeys;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;
    @Autowired dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccountsRepo;
    @Autowired dev.pointsman.gateway.tenancy.UsageEventRepository usageEvents;
    @Autowired dev.pointsman.gateway.tenancy.AdminAuditEventRepository auditEvents;
    @Autowired dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    @Autowired dev.pointsman.gateway.control.ControlVersionRepository controlVersions;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
    private final JsonMapper json = JsonMapper.builder().addModule(new ParameterNamesModule()).build();

    private LettuceConnectionFactory redisFactory;
    private AuthRedis authRedis;
    private IdentityAdminService admin;   // "instance A" — the control plane doing the mutation
    /** Instance A's rule snapshot - REAL since M-1. It was a mock: the seam that did not fan out was
     *  mocked away in the test that established fan-out for its neighbour. */
    private dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshotA;

    @BeforeEach
    void setUp() {
        redisFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        authRedis = new AuthRedis(redisFactory);
        ruleSnapshotA = new dev.pointsman.gateway.core.store.LimitRuleSnapshot(limitRules);
        ruleSnapshotA.reload();
        admin = new IdentityAdminService(orgs, apps, users, apiKeys, keyFactory, usageEvents,
                new dev.pointsman.gateway.tenancy.AdminAuditor(auditEvents),
                Optional.of(new IdentityInvalidator(authRedis)),
                org.mockito.Mockito.mock(IdentityResolver.class),
                org.mockito.Mockito.mock(dev.pointsman.gateway.registry.ModelRegistry.class),
                new EffectiveAllowSetCalculator(true),
                new LimitClamp(orgs, apps, users, new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        limitRules),
                new dev.pointsman.gateway.retention.RetentionService(
                        org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class),
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                        new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        365, 730, 30, 10_000, false, 365, 90, 90, 3650, 30),
                org.mockito.Mockito.mock(dev.pointsman.gateway.core.store.CoreProjector.class),
                ruleSnapshotA,
                null /* PolicyValueSnapshot - reload is null-tolerant in manual slices */,
                limitRules,   // REAL since M-1: a mocked repository here let the rule door write nothing

                org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.AdminAccountRepository.class),
                dev.pointsman.gateway.identity.LimitWriteGuard.enforcerPresent(),
                null /* CoreStore - the tree-scope door is not under test here */);
    }

    /** M-1 wiring for instance A: bump, reload locally, publish control.changed. */
    /**
     * Multi-instance slice B, finding M-3. {@code DELETE /internal/cache} reaches one instance, which
     * cleared its own L1 and the shared L2; the other N-1 kept serving their L1 entries for up to
     * fifteen minutes - and an L1 hit after an invalidation is a stale hit, reached for exactly the
     * reasons stale is unacceptable (a poisoned entry, a corrected answer, an offboarded tenant).
     *
     * <p>Instance B is the production listener over its own L1; instance A is a real CacheService
     * with the fan-out wired the way the context wires it. A flushes a tenant through its door; B's
     * entry must be gone within seconds. Then the refusal half: a message spelling the tenant as a
     * glob is refused on the wire the way the door refuses it, applied nowhere, counted once.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aCacheFlushOnOneInstanceDropsL1OnAnotherInstance() throws Exception {
        var props = new dev.pointsman.gateway.cache.CacheProperties(true, "exact", "v1", 20, false,
                new dev.pointsman.gateway.cache.CacheProperties.L1(10_000, 15),
                new dev.pointsman.gateway.cache.CacheProperties.L2(24, 0.85),
                Map.of("text", new dev.pointsman.gateway.cache.CacheProperties.ModalityConfig(
                        true, 0.92, "hashing-text-v1", false)),
                Map.of());
        var entry = new dev.pointsman.gateway.api.dto.ChatCompletionResponse("id", "chat.completion", 1L,
                "gpt-4o-mini", List.of(new dev.pointsman.gateway.api.dto.ChatChoice(0,
                        new dev.pointsman.gateway.api.dto.ChatMessage("assistant", "stale after a flush"),
                        "stop")), null);

        // Instance B: its own L1 holding an entry, and the production listener over it.
        var metersB = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var l1B = new dev.pointsman.gateway.cache.ExactMatchCache(props, true);
        l1B.put("acme-exact-key", entry);
        RedisMessageListenerContainer listenerB = dev.pointsman.gateway.cache.CacheInvalidationListener
                .container(redisFactory, m -> l1B.clear(), metersB);
        listenerB.afterPropertiesSet();
        listenerB.start();
        Thread.sleep(300);   // let the subscription establish before any publish

        // Instance A: a real CacheService (L2 mocked - the shared tier is not what this proves) with
        // the fan-out the context injects. Without setInvalidationFanOut the scene is red (it was).
        var l2A = org.mockito.Mockito.mock(dev.pointsman.gateway.cache.SemanticCache.class);
        var env = new org.springframework.mock.env.MockEnvironment();
        var extractor = new dev.pointsman.gateway.cache.content.ContentExtractor();
        var serviceA = new dev.pointsman.gateway.cache.CacheService(props, extractor,
                List.of(new dev.pointsman.gateway.cache.fingerprint.TextFingerprinter()),
                new dev.pointsman.gateway.cache.ExactMatchCache(props, true), l2A,
                new dev.pointsman.gateway.cache.SingleFlight(60_000),
                new dev.pointsman.gateway.cache.TemperatureCachePolicy(env, props),
                new dev.pointsman.gateway.cache.ContextResolver(extractor,
                        new dev.pointsman.gateway.cache.ContextCachePolicy(env),
                        new dev.pointsman.gateway.cache.CacheContextClient(
                                new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50),
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                dev.pointsman.gateway.cache.CacheHitSampler.disabled(),
                io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), true, 100);
        serviceA.setInvalidationFanOut(new dev.pointsman.gateway.cache.CacheInvalidationPublisher(
                authRedis, new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        try {
            assertThat(l1B.get("acme-exact-key")).as("B serves its L1 before any flush").isNotNull();

            serviceA.invalidateTenant("acme");   // A's door: L1 (A), L2 (shared), then the wire

            long deadline = System.currentTimeMillis() + 3_000;
            while (l1B.get("acme-exact-key") != null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(l1B.get("acme-exact-key"))
                    .as("B's L1 entry after A flushed the tenant (TTL is 15 minutes, so only the wire explains it)")
                    .isNull();
            assertThat(metersB.counter("gateway.cache.invalidation.received", "scope", "tenant").count())
                    .isEqualTo(1.0);

            // The refusal half: a glob on the wire is refused exactly as the door refuses it (8.19).
            l1B.put("acme-exact-key", entry);
            authRedis.publish(dev.pointsman.gateway.cache.CacheInvalidationPublisher.CHANNEL, "tenant:*");
            deadline = System.currentTimeMillis() + 1_500;
            while (metersB.counter("gateway.cache.invalidation.refused").count() < 1.0
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(metersB.counter("gateway.cache.invalidation.refused").count()).isEqualTo(1.0);
            assertThat(l1B.get("acme-exact-key")).as("a refused message is applied nowhere").isNotNull();
        } finally {
            listenerB.stop();
            listenerB.destroy();
        }
    }

    private void wireControlChange() {
        admin.setControlChange(new dev.pointsman.gateway.control.ControlPlaneChange(controlVersions,
                new dev.pointsman.gateway.control.ControlPlaneSnapshots(ruleSnapshotA, null, null, null),
                Optional.of(new dev.pointsman.gateway.control.ControlChangePublisher(authRedis))));
    }

    @AfterEach
    void tearDown() {
        redisFactory.destroy();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void parentSuspendAndReactivatePropagateToEveryChildKeyOnAnotherInstance() throws Exception {
        // Chain org → app → user; two keys that reach the org by DIFFERENT routes. The via-user key is in
        // the org's fan-out set only because issueKey copied org_id onto its row (D3) — a join-based
        // enumeration bug would miss exactly this key.
        Organization org = admin.createOrganization("fanout-org", LimitSpec.NONE);
        App app = admin.createApp(org.getId(), "fanout-app", LimitSpec.NONE);
        User user = admin.createUser(null, app.getId(), "fan@x.com", LimitSpec.NONE);
        IssuedKey viaUser = admin.issueKey(new KeySpec(null, user.getId(), null, null, null, null, null, KeyKind.SERVICE, null));
        IssuedKey viaOrg = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null, KeyKind.SERVICE, null));

        // "Instance B": own L1 with a 5-MINUTE TTL (a flip within seconds can only be the push, not
        // expiry) + its own invalidation listener — exactly what a second gateway process runs.
        IdentityResolver resolverB = new IdentityResolver(apiKeys, orgs, apps, users, adminAccountsRepo, keyFactory,
                Optional.of(authRedis), json, null /* CoreStore - no scopes in this slice */, 50_000, 300, 300, 600, 5, 0.0);
        RedisMessageListenerContainer listenerB = new RedisMessageListenerContainer();
        listenerB.setConnectionFactory(redisFactory);
        listenerB.afterPropertiesSet();
        listenerB.start();
        listenerB.addMessageListener(
                (m, p) -> resolverB.evictLocal(new String(m.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(IdentityCacheKeys.INVALIDATE_CHANNEL));
        Thread.sleep(300);   // let the subscription establish before any publish

        try {
            // B serves traffic: both bundles cached ACTIVE in its L1 (would stay so for 5 minutes).
            assertThat(resolverB.resolve(viaUser.rawKey()).orElseThrow().active()).isTrue();
            assertThat(resolverB.resolve(viaOrg.rawKey()).orElseThrow().active()).isTrue();

            // Instance A suspends the ORG → commit → enumerate child hashes → DEL L2 ×2 + publish ×2.
            admin.suspendOrganization(org.getId());
            awaitActive(resolverB, viaUser.rawKey(), false, "via-user key inactive after org suspend");
            awaitActive(resolverB, viaOrg.rawKey(), false, "via-org key inactive after org suspend");

            // And BACK: reactivate — B is now caching the INACTIVE bundles just as stubbornly.
            admin.reactivateOrganization(org.getId());
            awaitActive(resolverB, viaUser.rawKey(), true, "via-user key active after org reactivate");
            awaitActive(resolverB, viaOrg.rawKey(), true, "via-org key active after org reactivate");
        } finally {
            listenerB.stop();
            listenerB.destroy();
        }
    }

    /**
     * V34 enforcement - the OWNER fan-out, same two-instance shape as the parent test above:
     * disabling an account through the account service must stop that account's personal keys
     * on another instance within seconds (push), and re-enabling must restore them - the
     * reversibility the bounded-not-severed shape was chosen for. B's 5-minute TTL means a flip
     * inside the 3-second await can only be the invalidation, never expiry.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void accountDisableAndReEnablePropagateToItsPersonalKeysOnAnotherInstance() throws Exception {
        dev.pointsman.gateway.tenancy.AdminAccount owner = adminAccountsRepo.save(
                new dev.pointsman.gateway.tenancy.AdminAccount("fanout-owner", "hash", dev.pointsman.gateway.tenancy.Role.ADMIN));
        // A second enabled global administrator: disabling the owner must not be refused by the
        // last-global-administrator rule (b0c3fdf1), which is not what this test is about.
        adminAccountsRepo.save(new dev.pointsman.gateway.tenancy.AdminAccount("fanout-keeper", "hash",
                dev.pointsman.gateway.tenancy.Role.ADMIN));
        dev.pointsman.gateway.tenancy.AdminAccountService accountService =
                new dev.pointsman.gateway.tenancy.AdminAccountService(adminAccountsRepo,
                        org.springframework.security.crypto.password.NoOpPasswordEncoder.getInstance(),
                        new dev.pointsman.gateway.tenancy.AdminAuditor(auditEvents), admin);

        Organization org = admin.createOrganization("owner-org", LimitSpec.NONE);
        IssuedKey personal = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null,
                KeyKind.PERSONAL, owner.getId()));
        IssuedKey service = admin.issueKey(new KeySpec(null, null, null, org.getId(), null, null, null,
                KeyKind.SERVICE, null));

        IdentityResolver resolverB = new IdentityResolver(apiKeys, orgs, apps, users, adminAccountsRepo, keyFactory,
                Optional.of(authRedis), json, null /* CoreStore - no scopes in this slice */, 50_000, 300, 300, 600, 5, 0.0);
        RedisMessageListenerContainer listenerB = new RedisMessageListenerContainer();
        listenerB.setConnectionFactory(redisFactory);
        listenerB.afterPropertiesSet();
        listenerB.start();
        listenerB.addMessageListener(
                (m, p) -> resolverB.evictLocal(new String(m.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(IdentityCacheKeys.INVALIDATE_CHANNEL));
        Thread.sleep(300);

        try {
            assertThat(resolverB.resolve(personal.rawKey()).orElseThrow().active()).isTrue();
            assertThat(resolverB.resolve(service.rawKey()).orElseThrow().active()).isTrue();

            // The service is built by hand (no Spring proxy), so its @Transactional does not apply; run each call
            // in the transaction the proxy gives it in production - its administrator row lock requires one.
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            tx.executeWithoutResult(s -> accountService.updateUser(owner.getId(), false, null));
            awaitActive(resolverB, personal.rawKey(), false, "personal key inactive after owner disable");
            // the service key is untouched - no owner, no fourth parent, no fan-out membership
            assertThat(resolverB.resolve(service.rawKey()).orElseThrow().active()).isTrue();

            tx.executeWithoutResult(s -> accountService.updateUser(owner.getId(), true, null));
            awaitActive(resolverB, personal.rawKey(), true, "personal key active after owner re-enable");
        } finally {
            listenerB.stop();
            listenerB.destroy();
        }
    }

    /** Polls B (≤3s) until the key's bundle reports the expected active state — push, never TTL (5 min). */
    private void awaitActive(IdentityResolver resolver, String rawKey, boolean expected, String what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            if (resolver.resolve(rawKey).orElseThrow().active() == expected) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(resolver.resolve(rawKey).orElseThrow().active()).as(what).isEqualTo(expected);
    }

    /**
     * Multi-instance slice A, finding M-1. Four control-plane snapshots reloaded only on the instance
     * that took the write; on N instances a tightened limit took effect on one while N-1 compared the
     * shared counters against a stale ceiling, every one of them answering 200 to the operator.
     *
     * <p>The scene is BEHAVIOUR, not snapshot contents: instance B runs its own rule snapshot and
     * its own limits engine over the shared counter store, subscribed to {@code control.changed} the
     * way a second gateway process is. Instance A writes a requests rule of one at an organisation. B
     * must refuse the second request at that ceiling within seconds - a listener that fired and
     * reloaded the wrong reference would still admit it. Before the fix B admitted forever.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aLimitTightenedOnOneInstanceRefusesOnAnotherInstance() throws Exception {
        wireControlChange();   // instance A publishes; without this line the scene is red (it was)
        var ruleSnapshotB = new dev.pointsman.gateway.core.store.LimitRuleSnapshot(limitRules);
        ruleSnapshotB.reload();
        var snapshotsB = new dev.pointsman.gateway.control.ControlPlaneSnapshots(ruleSnapshotB, null, null, null);
        RedisMessageListenerContainer listenerB = new RedisMessageListenerContainer();
        listenerB.setConnectionFactory(redisFactory);
        listenerB.afterPropertiesSet();
        listenerB.start();
        listenerB.addMessageListener(
                (m, p) -> snapshotsB.reloadAll(Long.parseLong(new String(m.getBody(), StandardCharsets.UTF_8))),
                new ChannelTopic(dev.pointsman.gateway.control.ControlChangePublisher.CHANNEL));
        Thread.sleep(300);   // let the subscription establish before any publish

        var executor = new dev.pointsman.gateway.redis.RedisScriptExecutor(redisFactory);
        var props = new dev.pointsman.gateway.ratelimit.RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // frozen: the second request cannot be admitted by refill
        var strategies = new dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry(
                List.of(new dev.pointsman.gateway.ratelimit.TokenBucketStrategy(executor)), "token-bucket");
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry> strategyProvider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(strategyProvider.getIfAvailable()).thenReturn(strategies);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> executorProvider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(executorProvider.getIfAvailable()).thenReturn(executor);
        var engineB = new dev.pointsman.gateway.ratelimit.LimitRuleEngine(ruleSnapshotB, props, strategyProvider,
                executorProvider, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                java.time.Clock.systemUTC(), new dev.pointsman.gateway.ratelimit.PlatformCeilingRules(props),
                new dev.pointsman.gateway.ratelimit.DefaultKeyCeilingRules(
                        new dev.pointsman.gateway.tenancy.AuthProperties(null, null),
                        new dev.pointsman.gateway.ratelimit.RateLimitProperties()),
                new dev.pointsman.gateway.ratelimit.InMemoryBudgetTrustStore());
        try {
            // Instance A: an organisation, then a rule at its scope - requests, one per rolling minute -
            // through the rule door (the fixture mocks the projector that turns a LimitSpec into rule
            // rows, so the limit is written the way the rules editor writes it). Committed, effective on A.
            Organization org = admin.createOrganization("m1-org", LimitSpec.NONE);
            admin.createLimitRule("org", org.getId(), new IdentityAdminService.LimitRuleDraft(
                    java.util.Map.of(), List.of(),
                    dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, java.math.BigDecimal.ONE,
                    new dev.pointsman.gateway.core.limit.LimitWindow(
                            dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                            dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null),
                    dev.pointsman.gateway.core.limit.LimitAction.BLOCK, null, null));
            IdentityBundle bundle = TestBundles.bundle(java.util.UUID.randomUUID(), true, org.getId(), null, null,
                    IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                    new IdentityBundle.Limits(null), List.of());
            var path = dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(null, org.getId()).path();

            // Instance B: within three seconds, one request admits and the next is refused at A's ceiling.
            // Until B has the rule, every attempt admits and nothing is reserved on the rule's counter, so
            // the pair is deterministic the moment the rule lands.
            long deadline = System.currentTimeMillis() + 3_000;
            String refusal = null;
            while (System.currentTimeMillis() < deadline) {
                engineB.attempt(bundle, path, 0, null);
                refusal = engineB.attempt(bundle, path, 0, null).wouldRefuse();
                if ("rpm:org".equals(refusal)) {
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(refusal)
                    .as("instance B refuses the second request at the ceiling instance A wrote - the "
                            + "behaviour, not the snapshot; before M-1 B admitted every request forever")
                    .isEqualTo("rpm:org");
        } finally {
            listenerB.stop();
            listenerB.destroy();
        }
    }
}
