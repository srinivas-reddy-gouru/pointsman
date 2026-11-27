package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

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
import java.util.UUID;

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
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        r.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired ApiKeyRepository apiKeys;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;
    @Autowired dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts;
    @Autowired TestEntityManager em;

    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
    // JavaTimeModule since G09: production's mapper (Spring Boot's) has it; this fixture did not,
    // so every bundle carrying an Instant - a rotation window, and now expires_at - failed to
    // serialise and silently never reached L2 here. The rotation pin below passed without ever
    // exercising the L2 round trip of its own field.
    private final JsonMapper json = JsonMapper.builder().addModule(new ParameterNamesModule())
            .addModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule()).build();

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
        return new IdentityResolver(apiKeys, orgs, apps, users, adminAccounts, keyFactory, Optional.of(redis), json, null /* CoreStore - no scopes in this slice */,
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

    // V65 (16 Oct 2026): a key with no default model inherits its tenant's; a key's own default wins; the key's
    // omitted-model override rides the bundle, through the L2 JSON round trip, and a pre-V65 bundle reads it as null.
    @Test
    void theTenantDefaultModelFillsAKeyWithoutOneAndTheOmittedModelOverrideRidesTheBundle() throws Exception {
        Organization org = orgWithConcurrency("Defaults", 100);
        org.setDefaultModel("tenant-default");
        org = orgs.save(org);
        ApiKey plain = new ApiKey("h-v65-plain", "p", KeyKind.SERVICE, null);
        plain.setOrgId(org.getId());
        plain.setResolutionOmittedModel("refuse");
        apiKeys.saveAndFlush(plain);
        ApiKey own = new ApiKey("h-v65-own", "p", KeyKind.SERVICE, null);
        own.setOrgId(org.getId());
        own.setDefaultModel("key-default");
        apiKeys.saveAndFlush(own);
        em.clear();

        IdentityBundle inherits = resolver.buildBundle(reload(plain));
        assertThat(inherits.defaultModel()).isEqualTo("tenant-default");
        assertThat(inherits.resolutionOmittedModel()).isEqualTo("refuse");
        IdentityBundle keeps = resolver.buildBundle(reload(own));
        assertThat(keeps.defaultModel()).isEqualTo("key-default");
        assertThat(keeps.resolutionOmittedModel()).isNull();

        IdentityBundle round = json.readValue(json.writeValueAsString(inherits), IdentityBundle.class);
        assertThat(round.resolutionOmittedModel()).isEqualTo("refuse");
        com.fasterxml.jackson.databind.node.ObjectNode old = (com.fasterxml.jackson.databind.node.ObjectNode)
                json.readTree(json.writeValueAsString(inherits));
        old.remove("resolutionOmittedModel");
        assertThat(json.treeToValue(old, IdentityBundle.class).resolutionOmittedModel()).isNull();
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

    // ── V34 enforcement: the owner is the FOURTH fail-closed parent ──────────────
    // Mutations, each proven RED then restored:
    //  - M-SKIP-OWNER: ownerOk returns true unconditionally → the disabled-owner pin reddens
    //  - M-MISSING-OWNER-OK: a missing owner row tolerated → the deleted-owner pin reddens

    @Test
    void personalKeyStopsWhenItsOwnerIsDisabled_andReEnablingRestoresIt() {
        dev.pointsman.gateway.tenancy.AdminAccount owner = adminAccounts.save(
                new dev.pointsman.gateway.tenancy.AdminAccount("meera", "hash", dev.pointsman.gateway.tenancy.Role.ADMIN));
        ApiKey key = new ApiKey("h-owner", "p", KeyKind.PERSONAL, owner.getId());
        apiKeys.saveAndFlush(key);

        assertThat(resolver.buildBundle(reload(key)).active()).isTrue();

        owner.setEnabled(false);
        owner = adminAccounts.saveAndFlush(owner);
        assertThat(resolver.buildBundle(reload(key)).active())
                .as("bounded by the owner's live grants - a disabled owner stops the key")
                .isFalse();

        owner.setEnabled(true);
        owner = adminAccounts.saveAndFlush(owner);
        assertThat(resolver.buildBundle(reload(key)).active())
                .as("bounded, not severed - re-enabling restores the key; a revocation sweep could not")
                .isTrue();
    }

    @Test
    void deletedOwnerRowKillsThePersonalKey_thePathNoEventCovers() {
        dev.pointsman.gateway.tenancy.AdminAccount owner = adminAccounts.save(
                new dev.pointsman.gateway.tenancy.AdminAccount("raj", "hash", dev.pointsman.gateway.tenancy.Role.ADMIN));
        ApiKey key = new ApiKey("h-gone", "p", KeyKind.PERSONAL, owner.getId());
        apiKeys.saveAndFlush(key);
        assertThat(resolver.buildBundle(reload(key)).active()).isTrue();

        adminAccounts.delete(owner);
        adminAccounts.flush();

        assertThat(resolver.buildBundle(reload(key)).active())
                .as("an account row deleted outright kills its personal keys with no code having fired")
                .isFalse();
    }

    @Test
    void serviceAndUnclassifiedKeysAreUntouchedByAnyAccountsState() {
        dev.pointsman.gateway.tenancy.AdminAccount creator = adminAccounts.save(
                new dev.pointsman.gateway.tenancy.AdminAccount("creator", "hash", dev.pointsman.gateway.tenancy.Role.ADMIN));
        creator.setEnabled(false);
        adminAccounts.saveAndFlush(creator);

        ApiKey service = new ApiKey("h-svc-untouched", "p", KeyKind.SERVICE, null);
        apiKeys.saveAndFlush(service);
        ApiKey unclassified = new ApiKey("h-uncls-untouched", "p", KeyKind.UNCLASSIFIED, null);
        apiKeys.saveAndFlush(unclassified);

        // no owner recorded, no fourth parent - which is exactly what makes UNCLASSIFIED
        // enforce as service until somebody classifies it
        assertThat(resolver.buildBundle(reload(service)).active()).isTrue();
        assertThat(resolver.buildBundle(reload(unclassified)).active()).isTrue();
    }

    /**
     * V36: only a ROTATION window rides the bundle - a user-set expiry has no forgotten
     * deployment to warn, so it must carry nothing.
     */
    @Test
    void onlyARotationWindowRidesTheBundle_userSetExpiryCarriesNothing() {
        // Truncated to MICROS because the round trip demands it: Postgres timestamptz keeps
        // microseconds, and this value is asserted EQUAL after save-and-reload. Instant.now() on
        // macOS never carries nanos (the platform clock ticks in micros), so the untruncated form
        // passed here forever - and failed on every Linux CI run, where the JDK reads a
        // nanosecond clock. A test that only fails on the runner is this bug's signature.
        java.time.Instant windowEnd = java.time.Instant.now()
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(3600);

        ApiKey rotated = new ApiKey("h-rot", "p", KeyKind.SERVICE, null);
        rotated.setExpiresAt(windowEnd);
        rotated.setRotatedTo(UUID.randomUUID());
        apiKeys.saveAndFlush(rotated);
        assertThat(resolver.buildBundle(reload(rotated)).rotationExpiresAt()).isEqualTo(windowEnd);

        ApiKey userExpiry = new ApiKey("h-exp", "p", KeyKind.SERVICE, null);
        userExpiry.setExpiresAt(windowEnd);   // an expiry somebody CHOSE - nobody forgot it
        apiKeys.saveAndFlush(userExpiry);
        assertThat(resolver.buildBundle(reload(userExpiry)).rotationExpiresAt()).isNull();
    }

    /**
     * V35: VERIFICATION uses the pepper - a row hashed under a different pepper does not
     * resolve, which is exactly what makes a database dump alone useless for verifying guesses.
     */
    @Test
    void verificationUsesThePepper_theWrongOneFailsToResolve() {
        ApiKeyFactory wrongPepper = new ApiKeyFactory("a-different-pepper", new KeyFormat("test"));
        ApiKeyFactory.GeneratedKey mintedElsewhere = wrongPepper.newKey();
        apiKeys.saveAndFlush(new ApiKey(mintedElsewhere.keyHash(), mintedElsewhere.keyPrefix(), KeyKind.SERVICE, null));

        assertThat(resolver.resolve(mintedElsewhere.rawKey()))
                .as("the resolver's pepper computes a DIFFERENT hash - wrong pepper, no identity")
                .isEmpty();

        ApiKeyFactory.GeneratedKey mintedHere = keyFactory.newKey();
        apiKeys.saveAndFlush(new ApiKey(mintedHere.keyHash(), mintedHere.keyPrefix(), KeyKind.SERVICE, null));
        assertThat(resolver.resolve(mintedHere.rawKey()))
                .as("control: the matching pepper resolves")
                .isPresent();
    }

    /**
     * The fetch-count pin. No pre-existing pin counts the resolver's flat fetches (searched:
     * proxy-datasource, Hibernate statistics, Mockito verifies), so the fourth fetch is OBSERVED
     * here rather than assumed: exactly one owner fetch for a PERSONAL key, and none at all for
     * SERVICE / UNCLASSIFIED - the fetch is conditional, never skipped where it matters.
     */
    @Test
    void theFourthFetchHappensForPersonalKeysOnly() {
        dev.pointsman.gateway.tenancy.AdminAccount owner = adminAccounts.save(
                new dev.pointsman.gateway.tenancy.AdminAccount("counted", "hash", dev.pointsman.gateway.tenancy.Role.ADMIN));
        ApiKey personal = new ApiKey("h-count-p", "p", KeyKind.PERSONAL, owner.getId());
        apiKeys.saveAndFlush(personal);
        ApiKey service = new ApiKey("h-count-s", "p", KeyKind.SERVICE, null);
        apiKeys.saveAndFlush(service);
        ApiKey unclassified = new ApiKey("h-count-u", "p", KeyKind.UNCLASSIFIED, null);
        apiKeys.saveAndFlush(unclassified);
        em.clear();

        dev.pointsman.gateway.tenancy.AdminAccountRepository counting = org.mockito.Mockito.mock(
                dev.pointsman.gateway.tenancy.AdminAccountRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(adminAccounts));
        IdentityResolver counted = new IdentityResolver(apiKeys, orgs, apps, users, counting,
                keyFactory, Optional.of(authRedis), json, null /* CoreStore - no scopes in this slice */, 50_000, 10, 3, 60, 5, 0.2);

        counted.buildBundle(reload(personal));
        org.mockito.Mockito.verify(counting, org.mockito.Mockito.times(1)).findById(owner.getId());

        counted.buildBundle(reload(service));
        counted.buildBundle(reload(unclassified));
        org.mockito.Mockito.verifyNoMoreInteractions(counting);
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

    // ── G09 (September 2026 review): expiry means expiry, warm cache or not ──────────────
    // Inverted from ReviewGatewayLaunchTest#expiredKeyRemainsActiveInWarmCache, which warmed a
    // key expiring in two seconds and slept 2.3: here the injected clock advances instead, and
    // BOTH tiers are warm on purpose, since the tier that happened to be populated was the one
    // the review measured. Caffeine's own ticker is real time, so the L1 entry is still present
    // when the clock has moved: the bundle it returns is the frozen load-time verdict, and the
    // assertion is on usableAt(now), the judgement the filter makes on every authentication.

    private IdentityResolver clockedResolver(java.time.Clock clock) {
        return new IdentityResolver(apiKeys, orgs, apps, users, adminAccounts, keyFactory,
                Optional.of(authRedis), json, null /* CoreStore - no scopes in this slice */, clock,
                50_000, 10, 3, 60, 5, 0.2);
    }

    private long l2TtlSeconds(String sha) {
        try (var conn = redisFactory.getConnection()) {
            Long ttl = conn.keyCommands().ttl((IdentityCacheKeys.META_PREFIX + sha).getBytes(StandardCharsets.UTF_8));
            return ttl == null ? -1 : ttl;
        }
    }

    @Test
    void anExpiredKeyIsNotUsableFromAWarmL1OrL2_andNeitherTierOutlivesTheDeadline() {
        dev.pointsman.gateway.testkit.TestClock clock = new dev.pointsman.gateway.testkit.TestClock(
                java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        java.time.Instant expiresAt = clock.instant().plusSeconds(30);
        Organization org = orgs.save(orgWithConcurrency("Org", 1000));
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        String sha = keyFactory.hash(gk.rawKey());
        ApiKey key = new ApiKey(sha, gk.keyPrefix(), KeyKind.SERVICE, null);
        key.setOrgId(org.getId());
        key.setExpiresAt(expiresAt);
        apiKeys.saveAndFlush(key);

        IdentityResolver warm = clockedResolver(clock);
        IdentityBundle fresh = warm.resolve(gk.rawKey()).orElseThrow();          // L1 and L2 now warm
        assertThat(fresh.usableAt(clock.instant())).isTrue();
        assertThat(fresh.expiresAt()).as("the deadline rides the bundle").isEqualTo(expiresAt);
        assertThat(authRedis.get(IdentityCacheKeys.META_PREFIX + sha)).as("L2 warm").isPresent();
        assertThat(l2TtlSeconds(sha)).as("the L2 entry is bounded by the deadline, not the 60s default")
                .isBetween(1L, 30L);

        clock.advanceSeconds(31);                                                   // the deadline passes

        IdentityBundle fromL1 = warm.resolve(gk.rawKey()).orElseThrow();
        assertThat(fromL1.active()).as("the cached verdict is the frozen one - this IS the warm path").isTrue();
        assertThat(fromL1.usableAt(clock.instant()))
                .as("a key past its expires_at must not authenticate from a warm L1").isFalse();

        IdentityBundle fromL2 = clockedResolver(clock).resolve(gk.rawKey()).orElseThrow();   // cold L1, warm L2
        assertThat(fromL2.active()).as("served from L2: Postgres would have said inactive").isTrue();
        assertThat(fromL2.usableAt(clock.instant()))
                .as("a key past its expires_at must not authenticate from a warm L2").isFalse();
    }

    @Test
    void aRotationGraceEndingWhileWarmIsNotUsableEither() {
        dev.pointsman.gateway.testkit.TestClock clock = new dev.pointsman.gateway.testkit.TestClock(
                java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        java.time.Instant graceEnd = clock.instant().plusSeconds(3600);
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        String sha = keyFactory.hash(gk.rawKey());
        ApiKey old = new ApiKey(sha, gk.keyPrefix(), KeyKind.SERVICE, null);
        old.setExpiresAt(graceEnd);
        old.setRotatedTo(UUID.randomUUID());
        apiKeys.saveAndFlush(old);

        IdentityResolver warm = clockedResolver(clock);
        IdentityBundle inGrace = warm.resolve(gk.rawKey()).orElseThrow();
        assertThat(inGrace.rotationExpiresAt()).isEqualTo(graceEnd);
        assertThat(inGrace.usableAt(clock.instant())).isTrue();
        assertThat(l2TtlSeconds(sha)).as("an hour away: the configured TTL stands").isBetween(1L, 72L);

        clock.advanceSeconds(3601);

        assertThat(warm.resolve(gk.rawKey()).orElseThrow().usableAt(clock.instant()))
                .as("the grace window closed while the bundle was warm").isFalse();
    }

    @Test
    void theL1TtlIsBoundedByTheDeadlineWithAOneSecondFloor() {
        dev.pointsman.gateway.testkit.TestClock clock = dev.pointsman.gateway.testkit.TestClock.atDefault();
        IdentityResolver r = clockedResolver(clock);
        long tenSeconds = java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        assertThat(r.boundedByDeadline(tenSeconds, Optional.empty())).as("negative entry").isEqualTo(tenSeconds);
        assertThat(r.boundedByDeadline(tenSeconds, Optional.of(TestBundles.expiringAt(null))))
                .as("never expires").isEqualTo(tenSeconds);
        assertThat(r.boundedByDeadline(tenSeconds, Optional.of(TestBundles.expiringAt(clock.instant().plusSeconds(3)))))
                .as("three seconds away").isEqualTo(java.util.concurrent.TimeUnit.SECONDS.toNanos(3));
        assertThat(r.boundedByDeadline(tenSeconds, Optional.of(TestBundles.expiringAt(clock.instant().minusSeconds(3)))))
                .as("already past: one second, so the refusal is cheap but never immortal")
                .isEqualTo(java.util.concurrent.TimeUnit.SECONDS.toNanos(1));
        assertThat(r.boundedByDeadline(tenSeconds, Optional.of(TestBundles.expiringAt(java.time.Instant.parse("9999-12-31T00:00:00Z")))))
                .as("a conventional far-future expiry must not overflow a long of nanos into a 503")
                .isEqualTo(tenSeconds);
    }

    @Test
    void invalidationDeletesThePreG09EntryToo_forTheOneRolloutThatSharesARedis() {
        String sha = "rollout-sha";
        authRedis.setEx(IdentityCacheKeys.LEGACY_META_PREFIX + sha, "{}", java.time.Duration.ofMinutes(1));
        authRedis.setEx(IdentityCacheKeys.META_PREFIX + sha, "{}", java.time.Duration.ofMinutes(1));
        new IdentityInvalidator(authRedis).invalidate(sha);
        assertThat(authRedis.get(IdentityCacheKeys.META_PREFIX + sha)).isEmpty();
        assertThat(authRedis.get(IdentityCacheKeys.LEGACY_META_PREFIX + sha)).isEmpty();
    }
}
