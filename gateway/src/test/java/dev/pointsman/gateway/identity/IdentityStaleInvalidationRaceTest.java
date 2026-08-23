package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import dev.pointsman.gateway.testkit.ConcurrencyHarness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #25553 (CONCURRENCY axis) — stale-invalidation-under-load, LiteLLM's most-reported failure class, proven
 * as a permanent guard. Many readers hammer {@code resolve()} while an admin invalidation (suspend the org →
 * {@link IdentityInvalidator#invalidate} drops L2 → {@code evictLocal} drops L1) fires mid-flood.
 *
 * <p><b>Load-bearing NEGATIVE:</b> once the invalidation settles, no reader resurrects the stale (active)
 * bundle. The mechanism is the ordering — invalidate DROPS L2 <em>before</em> the L1 evict, so an L1 miss
 * after the evict can only re-read the fresh source, never a stale L2. Bounded mid-flight staleness (a reader
 * that hit L1 before the evict) is acceptable; a suspended account served active <em>after</em> the
 * invalidation is not.
 *
 * <p><b>Deterministic (no sleeps):</b> the {@link ConcurrencyHarness} barrier maximally overlaps the 16
 * readers with the invalidation; the assertion is on the SETTLED final resolve. It is interleaving-
 * independent because the suspend lands in the source before the race and the L2 drop precedes the L1 evict —
 * so no stale source survives for a post-evict load to resurrect from. Real Redis is the L2; the identity
 * source is mocked (no cross-thread JPA-transaction visibility problem — reader threads load freely).
 *
 * <p><b>Fix-vs-guard:</b> already correct under contention (L2-first ordering) → GUARD + mutation.
 *
 * <p><b>Mutation (skip the L2 drop → resurrection):</b> make {@link IdentityInvalidator#invalidate} skip the
 * L2 {@code DEL} and this reddens — after the L1 evict, a resolve re-reads the STALE L2 bundle and serves the
 * suspended account as active.
 */
@Testcontainers(disabledWithoutDocker = true)
class IdentityStaleInvalidationRaceTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private final ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
    private final OrganizationRepository orgs = mock(OrganizationRepository.class);
    private final AppRepository apps = mock(AppRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ApiKeyFactory keyFactory = new ApiKeyFactory("test-pepper", new KeyFormat("test"));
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
        // Long L1 TTL + no jitter so the EVICT — not TTL expiry — is what must clear L1 (isolates the mechanism).
        resolver = new IdentityResolver(apiKeys, orgs, apps, users,
                org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.AdminAccountRepository.class),
                keyFactory, Optional.of(authRedis), json, null /* CoreStore - no scopes in this slice */,
                50_000, 3_600, 3_600, 60, 5, 0.0);
    }

    @AfterEach
    void tearDown() {
        redisFactory.destroy();
    }

    @Test
    void concurrentReadersNeverResurrectAStaleBundleAfterInvalidation() {
        ApiKeyFactory.GeneratedKey gk = keyFactory.newKey();
        String sha = keyFactory.hash(gk.rawKey());
        UUID orgId = UUID.randomUUID();
        ApiKey key = new ApiKey(sha, gk.keyPrefix(), KeyKind.SERVICE, null);
        key.setOrgId(orgId);
        Organization org = new Organization("Org");
        when(apiKeys.findByKeyHash(sha)).thenReturn(Optional.of(key));
        when(orgs.findById(orgId)).thenReturn(Optional.of(org));

        // Warm L1 (and L2) with the OLD bundle: the account is ACTIVE.
        assertThat(resolver.resolve(gk.rawKey()).orElseThrow().active()).isTrue();

        // The admin change lands in the source of truth BEFORE the race: suspend the org.
        org.setStatus(AccountStatus.SUSPENDED);

        // Barrier race: 16 readers hammer resolve() while the admin invalidation fires mid-flood.
        int readers = 16;
        ConcurrencyHarness.Results<Boolean> race = ConcurrencyHarness.race(readers + 1, i -> {
            if (i == 0) {
                new IdentityInvalidator(authRedis).invalidate(sha);   // DEL L2 (L2-first), then publish
                resolver.evictLocal(sha);                             // the L1 evict the pub/sub listener does
                return Boolean.TRUE;
            }
            for (int r = 0; r < 200; r++) {
                resolver.resolve(gk.rawKey());   // some hit stale L1 (fine), some re-load after the evict
            }
            return Boolean.TRUE;
        });

        assertThat(race.failures()).as("no reader crashed under contention").isEmpty();
        // The NEGATIVE: after the invalidation settles, the suspended account is NOT served active.
        assertThat(resolver.resolve(gk.rawKey()).orElseThrow().active())
                .as("#25553: no stale ACTIVE bundle survives the invalidation under concurrent read load")
                .isFalse();
    }

}