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
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.flyway.enabled", () -> "false");
    }

    @Autowired ApiKeyRepository apiKeys;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;
    @Autowired dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccountsRepo;
    @Autowired dev.pointsman.gateway.tenancy.UsageEventRepository usageEvents;
    @Autowired dev.pointsman.gateway.tenancy.AdminAuditEventRepository auditEvents;

    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
    private final JsonMapper json = JsonMapper.builder().addModule(new ParameterNamesModule()).build();

    private LettuceConnectionFactory redisFactory;
    private AuthRedis authRedis;
    private IdentityAdminService admin;   // "instance A" — the control plane doing the mutation

    @BeforeEach
    void setUp() {
        redisFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        authRedis = new AuthRedis(redisFactory);
        admin = new IdentityAdminService(orgs, apps, users, apiKeys, keyFactory, usageEvents,
                new dev.pointsman.gateway.tenancy.AdminAuditor(auditEvents),
                Optional.of(new IdentityInvalidator(authRedis)),
                org.mockito.Mockito.mock(IdentityResolver.class),
                org.mockito.Mockito.mock(dev.pointsman.gateway.registry.ModelRegistry.class),
                new EffectiveAllowSetCalculator(true),
                new LimitClamp(orgs, apps, users, new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        org.mockito.Mockito.mock(dev.pointsman.gateway.core.store.LimitRuleRepository.class)),
                new dev.pointsman.gateway.retention.RetentionService(
                        org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class),
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                        new dev.pointsman.gateway.ratelimit.RateLimitProperties(),
                        365, 730, 30, 10_000, false, 365, 90, 90, 3650, 30),
                org.mockito.Mockito.mock(dev.pointsman.gateway.core.store.CoreProjector.class),
                org.mockito.Mockito.mock(dev.pointsman.gateway.core.store.LimitRuleSnapshot.class),
                null /* PolicyValueSnapshot - reload is null-tolerant in manual slices */,
                org.mockito.Mockito.mock(dev.pointsman.gateway.core.store.LimitRuleRepository.class),
                org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.AdminAccountRepository.class),
                dev.pointsman.gateway.identity.LimitWriteGuard.enforcerPresent(),
                null /* CoreStore - the tree-scope door is not under test here */);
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

            accountService.updateUser(owner.getId(), false, null);
            awaitActive(resolverB, personal.rawKey(), false, "personal key inactive after owner disable");
            // the service key is untouched - no owner, no fourth parent, no fan-out membership
            assertThat(resolverB.resolve(service.rawKey()).orElseThrow().active()).isTrue();

            accountService.updateUser(owner.getId(), true, null);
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
}
