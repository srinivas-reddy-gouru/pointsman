package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arc G phase 4: {@code hasHeadroom} stops returning true for everyone.
 *
 * <p>Phase 3 shipped the seam and said so in its javadoc - "today NO per-member limit can be
 * declared, so round-robin is the whole of the live behaviour". The column now exists, and these
 * pin what plugging it in must and must not do.
 *
 * <p>The one that matters is {@link #M_A_MEMBER_LIMIT_IS_NOT_A_PROVIDER_LIMIT}. The tally the
 * limit is measured against had to re-key from provider name to member id, and reading the
 * provider-name tally instead would pass every other test here while cooling every key the moment
 * the PROVIDER got busy - the exact false coupling pools exist to remove, reintroduced one level
 * down.
 */
class ProviderCredentialHeadroomTest {

    private static final UUID SMALL = UUID.randomUUID();
    private static final UUID LARGE = UUID.randomUUID();

    private static final RouteCandidate DEEPSEEK = RouteCandidate.of("deepseek", "deepseek-chat");
    private static final RouteCandidate SIBLING_MODEL = RouteCandidate.of("deepseek", "deepseek-coder");

    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final ProviderHealthRegistry health =
            new ProviderHealthRegistry(new RoutingProperties(List.of(), "deepseek"));

    /** deepseek holds two keys: a small one with a declared ceiling and a large one without. */
    private static RegistrySnapshot snapshotWith(Long smallLimit, Long largeLimit) {
        RegistrySnapshot.ProviderEntry deepseek = new RegistrySnapshot.ProviderEntry(
                "deepseek", "openai_compatible", "https://api.deepseek.com",
                Map.of(), Map.of(), 30_000, true, "env:HOME", true,
                List.of(new RegistrySnapshot.ProviderCredential(
                                SMALL, "small", "env:HOME", true, true, smallLimit),
                        new RegistrySnapshot.ProviderCredential(
                                LARGE, "large", "env:PATH", true, true, largeLimit)));
        return new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(), Map.of("deepseek", deepseek));
    }

    private ProviderCredentialPool poolOver(RegistrySnapshot snapshot) {
        return new ProviderCredentialPool(cooldown, () -> snapshot, health, new SimpleMeterRegistry());
    }

    /**
     * M-A-MEMBER-AT-ITS-CEILING-IS-NOT-SELECTED. The behaviour change: a key that has spent its
     * declared minute stops being chosen while a sibling with room is available. Before the column
     * existed round-robin handed it every other request regardless.
     */
    @Test
    void M_A_MEMBER_AT_ITS_CEILING_IS_NOT_SELECTED() {
        RegistrySnapshot snapshot = snapshotWith(1_000L, null);
        ProviderCredentialPool pool = poolOver(snapshot);

        health.recordOutbound("deepseek", SMALL.toString(), 900, 100);   // 1000 of 1000

        // Ten attempts, and not one of them lands on the exhausted key.
        for (int i = 0; i < 10; i++) {
            assertThat(pool.select(DEEPSEEK, 50))
                    .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(LARGE));
        }
    }

    /**
     * M-A-MEMBER-LIMIT-IS-NOT-A-PROVIDER-LIMIT. The tally is keyed by MEMBER, so one key's spend
     * is invisible to its sibling's headroom.
     *
     * <p>Both keys declare the same ceiling and only one of them spends it. Read against the
     * provider-name tally - the tally that existed before this phase - the spend would count
     * against BOTH and the whole pool would go cold at once, which is the false coupling the
     * phase-3 javadoc refused by name.
     */
    @Test
    void M_A_MEMBER_LIMIT_IS_NOT_A_PROVIDER_LIMIT() {
        RegistrySnapshot snapshot = snapshotWith(1_000L, 1_000L);
        ProviderCredentialPool pool = poolOver(snapshot);

        health.recordOutbound("deepseek", SMALL.toString(), 900, 100);

        assertThat(health.getCurrentTpm("deepseek")).isEqualTo(1_000L);   // the provider total moved
        for (int i = 0; i < 6; i++) {
            assertThat(pool.select(DEEPSEEK, 50))                          // the sibling did not
                    .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(LARGE));
        }
    }

    /**
     * M-A-KEYS-CEILING-SPANS-ITS-MODELS. The cooldown is keyed by (deployment, member) because a
     * 429 is a fact about one deployment's rate class. The TPM tally is keyed by the MEMBER ALONE,
     * because the column is one number for the key and a key's minute is consumed by everything
     * sent through it. Spend it on one model and the other model's request sees no room either.
     */
    @Test
    void M_A_KEYS_CEILING_SPANS_ITS_MODELS() {
        RegistrySnapshot snapshot = snapshotWith(1_000L, null);
        ProviderCredentialPool pool = poolOver(snapshot);

        health.recordOutbound("deepseek", SMALL.toString(), 1_000, 0);

        assertThat(pool.select(SIBLING_MODEL, 50))
                .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(LARGE));
    }

    /**
     * M-NO-DECLARED-CEILING-IS-ROUND-ROBIN-EXACTLY-AS-TODAY. The property that has held through
     * every phase of this arc: a deployment nobody has configured behaves precisely as it did
     * before the phase landed. Null limit means infinite headroom, so both keys stay choosable
     * and the cursor alternates.
     */
    @Test
    void M_NO_DECLARED_CEILING_IS_ROUND_ROBIN_EXACTLY_AS_TODAY() {
        ProviderCredentialPool pool = poolOver(snapshotWith(null, null));

        health.recordOutbound("deepseek", SMALL.toString(), 9_000_000, 0);   // spend does not matter

        List<UUID> chosen = List.of(
                pool.select(DEEPSEEK, 1).orElseThrow().id(),
                pool.select(DEEPSEEK, 1).orElseThrow().id(),
                pool.select(DEEPSEEK, 1).orElseThrow().id(),
                pool.select(DEEPSEEK, 1).orElseThrow().id());
        assertThat(chosen).containsExactly(SMALL, LARGE, SMALL, LARGE);
    }

    /**
     * M-EVERY-KEY-FULL-STILL-SERVES. A provider limit REDIRECTS; only a tenant limit REFUSES -
     * the separation the arc opens with. When every member is over its declared ceiling the pool
     * still hands one back rather than emptying, because the ceiling is the operator's estimate of
     * the vendor's and the vendor is the one that actually says no. Emptying here would turn a
     * conservative number into a self-inflicted 503.
     *
     * <p>This is also what keeps a pool of ONE identical to today: its single key at its ceiling
     * still serves, exactly as it did when no key could declare one.
     */
    @Test
    void M_EVERY_KEY_FULL_STILL_SERVES() {
        RegistrySnapshot snapshot = snapshotWith(100L, 100L);
        ProviderCredentialPool pool = poolOver(snapshot);

        health.recordOutbound("deepseek", SMALL.toString(), 500, 0);
        health.recordOutbound("deepseek", LARGE.toString(), 500, 0);

        assertThat(pool.select(DEEPSEEK, 50)).isPresent();
    }

    /**
     * M-A-COOLED-KEY-IS-STILL-EXCLUDED-WITH-EVERYONE-FULL. The degrade above must not resurrect a
     * COOLED member. Cooling and capacity are different facts: a 429 is the vendor having said no,
     * a ceiling is the operator predicting it might. The prediction may be overridden; the
     * observation may not.
     */
    @Test
    void M_A_COOLED_KEY_IS_STILL_EXCLUDED_WITH_EVERYONE_FULL() {
        RegistrySnapshot snapshot = snapshotWith(100L, 100L);
        ProviderCredentialPool pool = poolOver(snapshot);

        health.recordOutbound("deepseek", SMALL.toString(), 500, 0);
        health.recordOutbound("deepseek", LARGE.toString(), 500, 0);
        pool.cooldown(DEEPSEEK.id(), memberOf(snapshot, SMALL));

        for (int i = 0; i < 4; i++) {
            assertThat(pool.select(DEEPSEEK, 50))
                    .hasValueSatisfying(m -> assertThat(m.id()).isEqualTo(LARGE));
        }
    }

    private static RegistrySnapshot.ProviderCredential memberOf(RegistrySnapshot snapshot, UUID id) {
        return snapshot.providers().get("deepseek").providerCredentials().stream()
                .filter(m -> id.equals(m.id())).findFirst().orElseThrow();
    }
}
