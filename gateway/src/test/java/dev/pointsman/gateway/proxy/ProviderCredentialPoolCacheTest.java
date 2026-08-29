package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc G phase 2: the ChatModel cache keys by (provider, provider-credential), not by provider name.
 *
 * <p>Behind every entry sit an HTTP client and a connection pool, and the entry is stamped with a
 * config fingerprint that includes the credential ref. Keyed by name alone, two keys on one
 * provider would fight over one slot and rebuild the client on every alternation - closing a live
 * pool and building a fresh one per request, which is worse than having one key at all.
 *
 * <p>The refs are {@code env:HOME} and {@code env:PATH} for the reason
 * {@code DynamicChatModelCacheTest} already states: env vars guaranteed present, so a build
 * succeeds without the test depending on a secret existing. They differ from each other, which is
 * the point - two members of one provider differ in exactly their ref and nothing else.
 */
class ProviderCredentialPoolCacheTest {

    private static final UUID PROVIDER_ID = UUID.randomUUID();
    private static final UUID SIBLING_ID = UUID.randomUUID();

    private static RegistrySnapshot.ProviderEntry twoKeyProvider() {
        return new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true,
                List.of(RegistrySnapshot.ProviderCredential.primary(PROVIDER_ID, "env:HOME", true),
                        new RegistrySnapshot.ProviderCredential(
                                SIBLING_ID, "second", "env:PATH", true, true)));
    }

    private DynamicChatModelCache cache() {
        return new DynamicChatModelCache(new SimpleMeterRegistry());
    }

    /**
     * M-CACHE-KEYS-BY-CREDENTIAL. Two members of one pool are two live entries, each with its own
     * client and connection pool - not one entry thrashing between them.
     */
    @Test
    void M_CACHE_KEYS_BY_CREDENTIAL_twoMembersAreTwoEntries() {
        DynamicChatModelCache cache = cache();
        RegistrySnapshot.ProviderEntry provider = twoKeyProvider();

        DynamicChatModelCache.Entry a = cache.ensureEntry(provider, provider.providerCredentials().get(0));
        DynamicChatModelCache.Entry b = cache.ensureEntry(provider, provider.providerCredentials().get(1));

        assertThat(a).isNotSameAs(b);
        assertThat(a.chatModel()).isNotSameAs(b.chatModel());
        assertThat(cache.size()).isEqualTo(2);
    }

    /**
     * M-ROTATION-DRAINS-THE-OLD-CLIENT (Arc G phase 4). Rotation replaces the secret behind a LIVE
     * key while keeping the key's id, which is what makes it not a create plus a delete - three
     * things correlate on that id: the ledger's spend attribution, the member cooldown key, and
     * this cache entry.
     *
     * <p>That stability is exactly what raises the lifecycle question: in-flight requests hold a
     * client built from the OLD ref, and if the entry were merely reused the pool would keep a live
     * client on a dead credential. It is not, and the reason is that rotation adds NO new lifecycle
     * - the entry is fingerprinted on the member's ref, so a rotation is a fingerprint change and
     * takes the same path a base_url or timeout edit has always taken. One cache key, a fresh entry
     * under it, and the predecessor CLOSED rather than dereferenced (it owns an HTTP client and a
     * connection pool).
     *
     * <p>DRAIN, NOT CUT, and that is the ruling: the close runs off-thread on the closer, JDK 21's
     * {@code HttpClient.close()} waits for in-flight exchanges, and the netty ConnectionProvider
     * releases connections as they return. A request already accepted by the provider under a key
     * that was valid when it was sent finishes on that key. Cutting would fail it for an operator
     * action it had nothing to do with.
     */
    @Test
    void M_ROTATION_DRAINS_THE_OLD_CLIENT() {
        DynamicChatModelCache cache = cache();
        RegistrySnapshot.ProviderEntry provider = twoKeyProvider();
        RegistrySnapshot.ProviderCredential before = provider.providerCredentials().get(1);
        // The rotation: same id, same label, a different env pointer behind it.
        RegistrySnapshot.ProviderCredential after = new RegistrySnapshot.ProviderCredential(
                SIBLING_ID, before.label(), "env:SHELL", true, true);
        RegistrySnapshot.ProviderEntry rotated = new RegistrySnapshot.ProviderEntry(
                provider.name(), provider.adapterType(), provider.baseUrl(), provider.quirks(),
                provider.extraHeaders(), provider.timeoutMs(), provider.enabled(),
                provider.credentialRef(), provider.credentialPresent(),
                java.util.List.of(provider.providerCredentials().get(0), after));

        DynamicChatModelCache.Entry old = cache.ensureEntry(provider, before);
        DynamicChatModelCache.Entry fresh = cache.ensureEntry(rotated, after);
        cache.awaitCloses();

        assertThat(fresh).isNotSameAs(old);                          // rebuilt, not reused
        assertThat(fresh.fingerprint()).isNotEqualTo(old.fingerprint());
        assertThat(cache.size()).isEqualTo(1);                       // ONE key: same id, one slot
        assertThat(cache.entryFor("deepseek", SIBLING_ID)).isSameAs(fresh);
    }

    /**
     * M-CACHE-MEMBER-IS-STABLE. Asking for the same member twice returns the same entry, so the
     * alternation between two keys rebuilds nothing. Only meaningful beside the test above; the
     * two together say "two entries, each stable".
     */
    @Test
    void M_CACHE_MEMBER_IS_STABLE_alternatingBetweenMembersRebuildsNothing() {
        DynamicChatModelCache cache = cache();
        RegistrySnapshot.ProviderEntry provider = twoKeyProvider();
        var first = provider.providerCredentials().get(0);
        var second = provider.providerCredentials().get(1);

        DynamicChatModelCache.Entry a1 = cache.ensureEntry(provider, first);
        DynamicChatModelCache.Entry b1 = cache.ensureEntry(provider, second);
        DynamicChatModelCache.Entry a2 = cache.ensureEntry(provider, first);
        DynamicChatModelCache.Entry b2 = cache.ensureEntry(provider, second);

        assertThat(a2).isSameAs(a1);
        assertThat(b2).isSameAs(b1);
        assertThat(cache.size()).isEqualTo(2);
    }

    /**
     * M-POOL-OF-ONE-IS-TODAY. The whole safety argument for this phase: a provider with no sibling
     * rows composes a pool of exactly one, and everything about it - the entry, its fingerprint,
     * the credential the client is built from - is what it was before pools existed.
     */
    @Test
    void M_POOL_OF_ONE_IS_TODAY_aSingleMemberBehavesExactlyAsBefore() {
        DynamicChatModelCache cache = cache();
        RegistrySnapshot.ProviderEntry single = new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true);

        assertThat(single.providerCredentials()).hasSize(1);
        assertThat(single.providerCredentials().get(0).isPrimary()).isTrue();
        assertThat(single.providerCredentials().get(0).ref()).isEqualTo("env:HOME");

        DynamicChatModelCache.Entry only =
                cache.ensureEntry(single, single.providerCredentials().get(0));
        assertThat(cache.size()).isEqualTo(1);
        // ...and the pre-pool call site resolves to that same entry, not a second one.
        assertThat(cache.ensureEntry(single)).isSameAs(only);
        assertThat(cache.size()).isEqualTo(1);
    }

    /**
     * M-POOL-NEVER-HOLDS-A-SECRET. A pool member carries {@code env:NAME} and nothing else. The
     * resolution chain is unchanged - the ref resolves at build time, never into storage or a
     * snapshot - and pools must not weaken that.
     */
    @Test
    void M_POOL_NEVER_HOLDS_A_SECRET_membersCarryRefsOnly() {
        for (RegistrySnapshot.ProviderCredential member : twoKeyProvider().providerCredentials()) {
            assertThat(member.ref()).startsWith("env:");
            assertThat(member.ref()).matches("^env:[A-Za-z_][A-Za-z0-9_]*$");
        }
    }

    /**
     * M-LIVE-MEMBERS-EXCLUDE-DISABLED-AND-ABSENT. What phase 3's selector will ask the pool: a
     * member is usable only when the operator has it switched on AND its env var resolved. A pool
     * whose every member fails that is a provider with no usable key, which is the generalisation
     * of today's {@code credentialPresent == false}.
     */
    @Test
    void M_LIVE_MEMBERS_EXCLUDE_DISABLED_AND_ABSENT() {
        RegistrySnapshot.ProviderEntry mixed = new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:A", true,
                List.of(RegistrySnapshot.ProviderCredential.primary(PROVIDER_ID, "env:A", true),
                        new RegistrySnapshot.ProviderCredential(SIBLING_ID, "off", "env:B", true, false),
                        new RegistrySnapshot.ProviderCredential(
                                UUID.randomUUID(), "unset", "env:C", false, true)));

        assertThat(mixed.livePoolMembers()).singleElement()
                .satisfies(m -> assertThat(m.isPrimary()).isTrue());

        RegistrySnapshot.ProviderEntry none = new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:A", false,
                List.of(RegistrySnapshot.ProviderCredential.primary(PROVIDER_ID, "env:A", false)));
        assertThat(none.livePoolMembers()).isEmpty();
    }
}
