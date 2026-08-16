package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.KeyKind;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ApiKey}'s active logic + allow-policy STATE (Spine ①: the entity stores policy; the
 * membership question moved to {@code EffectiveAllowSetCalculator} — the entity's old
 * {@code allowsModel()} is deleted so no string check can bypass the scope-chain intersection).
 */
class ApiKeyTest {

    @Test
    void activeAndAllowPolicyState() {
        ApiKey unrestricted = new ApiKey("h", "p", KeyKind.SERVICE, null);
        assertThat(unrestricted.isActive(Instant.now())).isTrue();
        assertThat(unrestricted.getAllowPolicy()).isEqualTo(AllowPolicyKind.INHERIT);   // absent list = INHERIT

        ApiKey scoped = new ApiKey("h2", "p2", KeyKind.SERVICE, null);
        scoped.setAllowedModels(List.of("gpt-4o-mini"));
        scoped.setAllowPolicy(AllowPolicyKind.EXPLICIT);
        assertThat(scoped.getAllowedModels()).containsExactly("gpt-4o-mini");
        assertThat(scoped.getAllowPolicy()).isEqualTo(AllowPolicyKind.EXPLICIT);

        ApiKey revoked = new ApiKey("h3", "p3", KeyKind.SERVICE, null);
        revoked.setStatus(KeyStatus.REVOKED);
        assertThat(revoked.isActive(Instant.now())).isFalse();

        ApiKey suspended = new ApiKey("h4", "p4", KeyKind.SERVICE, null);
        suspended.setStatus(KeyStatus.SUSPENDED);
        assertThat(suspended.isActive(Instant.now())).isFalse();

        ApiKey expired = new ApiKey("h5", "p5", KeyKind.SERVICE, null);
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(expired.isActive(Instant.now())).isFalse();
    }

    // ── V34: the kind-owner pairing is unrepresentable wrong (construction pins) ──

    @Test
    void personalWithoutAnOwnerIsUnrepresentable() {
        assertThatThrownBy(() -> new ApiKey("h", "p", KeyKind.PERSONAL, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot exist without one");
    }

    @Test
    void absentKindIsRefusedNamingBothKinds() {
        assertThatThrownBy(() -> new ApiKey("h", "p", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("personal")
                .hasMessageContaining("service");
    }

    @Test
    void nonPersonalWithAnOwnerIsRefused() {
        UUID somebody = UUID.randomUUID();
        assertThatThrownBy(() -> new ApiKey("h", "p", KeyKind.SERVICE, somebody))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only a personal key has an owner");
        assertThatThrownBy(() -> new ApiKey("h", "p", KeyKind.UNCLASSIFIED, somebody))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── V34: classification is settle-once ──

    @Test
    void aDeclaredKindIsImmutableAndSteersToReissue() {
        ApiKey declared = new ApiKey("h", "p", KeyKind.SERVICE, null);
        assertThatThrownBy(() -> declared.classify(KeyKind.PERSONAL, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reissue");
    }

    @Test
    void unclassifiedResolvesOnceEitherWay() {
        UUID owner = UUID.randomUUID();

        ApiKey toPersonal = new ApiKey("h", "p", KeyKind.UNCLASSIFIED, null);
        toPersonal.classify(KeyKind.PERSONAL, owner);
        assertThat(toPersonal.getKind()).isEqualTo(KeyKind.PERSONAL);
        assertThat(toPersonal.getOwnerAccountId()).isEqualTo(owner);
        // …and once settled, it is settled
        assertThatThrownBy(() -> toPersonal.classify(KeyKind.SERVICE, null))
                .isInstanceOf(IllegalStateException.class);

        ApiKey toService = new ApiKey("h2", "p2", KeyKind.UNCLASSIFIED, null);
        toService.classify(KeyKind.SERVICE, null);
        assertThat(toService.getKind()).isEqualTo(KeyKind.SERVICE);
        assertThat(toService.getOwnerAccountId()).isNull();
    }

    @Test
    void resolvingToPersonalRequiresNamingTheOwner() {
        ApiKey key = new ApiKey("h", "p", KeyKind.UNCLASSIFIED, null);
        assertThatThrownBy(() -> key.classify(KeyKind.PERSONAL, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("naming the account");
        assertThatThrownBy(() -> key.classify(KeyKind.UNCLASSIFIED, null))
                .as("nobody-was-asked cannot be declared")
                .isInstanceOf(IllegalArgumentException.class);
    }
}
