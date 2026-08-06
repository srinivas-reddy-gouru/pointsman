package io.illg.gateway.identity;

import io.illg.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves {@link IdentityResolver}'s four correctness properties against real Postgres + Redis: the D3
 * authoritative-on-key bundle build, parent-status fail-closed, negative caching in L1 AND L2, and
 * cross-instance pub/sub eviction. Skips gracefully without Docker.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class IdentityResolverTest {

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
    @Autowired TestEntityManager em;

    private final ApiKeyFactory keyFactory = new ApiKeyFactory();
    private final JsonMapper json = JsonMapper.builder().addModule(new ParameterNamesModule()).build();

    private LettuceConnectionFactory redisFactory;
    private AuthRedis authRedis;
    private IdentityResolver resolver;

    @BeforeEach
    void setUp() {
        redisFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        authRedis = new AuthRedis(redisFactory);
        resolver = newResolver(authRedis);
    }

    @AfterEach
    void tearDown() {
        redisFactory.destroy();
    }

    private IdentityResolver newResolver(AuthRedis redis) {
        return new IdentityResolver(apiKeys, orgs, apps, users, keyFactory, Optional.of(redis), json,
                50_000, 10, 3, 60, 5, 0.2);
    }

    // 1. D3 — authoritative-on-key: the bundle uses the key's stored org_id, NOT the user's org_id.
    @Test
    void buildsBundleFromKeyIdsNotDerivedFromUser() {
        Organization orgA = orgs.save(orgWithConcurrency("A", 100));
        Organization orgB = orgs.save(orgWithConcurrency("B", 999));
        User user = users.save(new User("u@x.com", orgA.getId(), null));   // user belongs to orgA

        ApiKey key = new ApiKey("h-d3", "p", KeyKind.SERVICE, null);
        key.setUserId(user.getId());
        key.setOrgId(orgB.getId());   // KEY points at orgB — deliberately inconsistent (AdminService would
        apiKeys.saveAndFlush(key);    // reject this at write time; here it proves the resolver trusts the key)
        em.clear();

        IdentityBundle bundle = resolver.buildBundle(reload(key));

        assertThat(bundle.orgId()).isEqualTo(orgB.getId());        // from the key, not the user's orgA
        assertThat(bundle.orgLimits().concurrency()).isEqualTo(999);   // orgB's limit, not orgA's 100
        assertThat(bundle.userId()).isEqualTo(user.getId());
        assertThat(bundle.active()).isTrue();
    }

    // 1b. A service-account key (only app_id/org_id, no user) resolves through the identical path.
    @Test
    void serviceAccountKeyWithoutUserResolvesIdentically() {
        Organization org = orgs.save(orgWithConcurrency("Org", 1000));
        App app = new App("App", org.getId());
        app.setConcurrencyLimit(500);
        apps.saveAndFlush(app);

        ApiKey key = new ApiKey("h-svc", "p", KeyKind.SERVICE, null);
        key.setOrgId(org.getId());
        key.setAppId(app.getId());   // no userId
        apiKeys.saveAndFlush(key);
        em.clear();

        IdentityBundle bundle = resolver.buildBundle(reload(key));

        assertThat(bundle.userId()).isNull();
        assertThat(bundle.userLimits()).isEqualTo(IdentityBundle.Limits.NONE);
        assertThat(bundle.appLimits().concurrency()).isEqualTo(500);
        assertThat(bundle.orgLimits().concurrency()).isEqualTo(1000);
        assertThat(bundle.active()).isTrue();
    }

    // 2. A suspended parent makes the identity inactive — fail closed.
    @Test
    void suspendedParentFailsClosed() {
        Organization org = orgs.save(orgWithConcurrency("Org", 1000));
        ApiKey key = new ApiKey("h-susp", "p", KeyKind.SERVICE, null);
        key.setOrgId(org.getId());
        apiKeys.saveAndFlush(key);

        assertThat(resolver.buildBundle(reload(key)).active()).isTrue();   // org ACTIVE → active

        org.setStatus(AccountStatus.SUSPENDED);
        orgs.saveAndFlush(org);

        assertThat(resolver.buildBundle(reload(key)).active()).isFalse();  // org SUSPENDED → inactive
    }

    // 3. An unknown key is negative-cached in L1 AND L2.
    @Test
    void negativeCachesUnknownKeyInL1AndL2() {
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();   // random key, never persisted
        String sha = keyFactory.hash(gk.rawKey());

        assertThat(resolver.resolve(gk.rawKey())).isEmpty();
        assertThat(authRedis.get(IdentityCacheKeys.INVALID_PREFIX + sha)).isPresent();   // L2 negative marker

        // L1 negative: drop the L2 marker; if the next resolve serves from L1 it will NOT re-touch Postgres
        // (which would re-write the L2 marker). The marker staying absent proves the L1 negative hit.
        authRedis.del(IdentityCacheKeys.INVALID_PREFIX + sha);
        assertThat(resolver.resolve(gk.rawKey())).isEmpty();
        assertThat(authRedis.get(IdentityCacheKeys.INVALID_PREFIX + sha)).isEmpty();
    }

    // 4. Pub/sub invalidation evicts another instance's L1 (where stale-revocation bugs hide).
    @Test
    void pubSubEvictionPropagatesAcrossInstances() throws Exception {
        Organization org = orgs.save(orgWithConcurrency("Org", 1000));
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        String sha = keyFactory.hash(gk.rawKey());
        ApiKey key = new ApiKey(sha, gk.keyPrefix(), KeyKind.SERVICE, null);
        key.setOrgId(org.getId());
        apiKeys.saveAndFlush(key);

        // "Instance B": its own resolver (own L1) sharing the same Redis, with its invalidation listener.
        IdentityResolver resolverB = newResolver(authRedis);
        RedisMessageListenerContainer listenerB = new RedisMessageListenerContainer();
        listenerB.setConnectionFactory(redisFactory);
        listenerB.afterPropertiesSet();
        listenerB.start();
        listenerB.addMessageListener(
                (m, p) -> resolverB.evictLocal(new String(m.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(IdentityCacheKeys.INVALIDATE_CHANNEL));
        Thread.sleep(300);   // let the subscription establish before we publish

        try {
            assertThat(resolverB.resolve(gk.rawKey()).orElseThrow().active()).isTrue();   // B caches active

            // Suspend in the DB and clear the shared L2 — B's L1 still holds the stale ACTIVE bundle.
            org.setStatus(AccountStatus.SUSPENDED);
            orgs.saveAndFlush(org);
            em.clear();
            authRedis.del(IdentityCacheKeys.META_PREFIX + sha);
            assertThat(resolverB.resolve(gk.rawKey()).orElseThrow().active()).isTrue();   // stale L1 hit

            // Invalidate from "instance A" → publish → B's listener evicts B's L1.
            new IdentityInvalidator(authRedis).invalidate(sha);

            boolean propagated = false;
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                if (!resolverB.resolve(gk.rawKey()).orElseThrow().active()) {
                    propagated = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(propagated).as("instance B re-read Postgres after pub/sub eviction").isTrue();
        } finally {
            listenerB.stop();
            listenerB.destroy();
        }
    }

    // Confirmation 1: a Redis *error* (not just Redis absent) fails open to empty → resolve via Postgres.
    @Test
    void resolvesViaPostgresWhenRedisErrors() {
        Organization org = orgs.save(orgWithConcurrency("Org", 1000));
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        ApiKey key = new ApiKey(keyFactory.hash(gk.rawKey()), gk.keyPrefix(), KeyKind.SERVICE, null);
        key.setOrgId(org.getId());
        apiKeys.saveAndFlush(key);
        em.clear();

        // AuthRedis pointed at a closed port → every Redis op throws → AuthRedis swallows it to empty/no-op.
        LettuceConnectionFactory deadRedis = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("localhost", 6390));
        deadRedis.afterPropertiesSet();
        deadRedis.start();
        try {
            IdentityResolver resolverWithDeadRedis = newResolver(new AuthRedis(deadRedis));
            Optional<IdentityBundle> bundle = resolverWithDeadRedis.resolve(gk.rawKey());
            assertThat(bundle).isPresent();               // resolved despite Redis erroring on every call
            assertThat(bundle.get().active()).isTrue();   // served from Postgres
        } finally {
            deadRedis.destroy();
        }
    }

    /** The limit columns retired with the dual-write - CONCURRENCY is the one column-backed
     *  limit left, so it now plays the level-marker role rpm played in these fixtures. */
    private Organization orgWithConcurrency(String name, int concurrency) {
        Organization o = new Organization(name);
        o.setConcurrencyLimit(concurrency);
        return o;
    }

    private ApiKey reload(ApiKey key) {
        em.clear();
        return apiKeys.findById(key.getId()).orElseThrow();
    }
}
