package io.illg.gateway.identity;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ApiKey}'s active logic + allow-policy STATE (Spine ①: the entity stores policy; the
 * membership question moved to {@code EffectiveAllowSetCalculator} — the entity's old
 * {@code allowsModel()} is deleted so no string check can bypass the scope-chain intersection).
 */
class ApiKeyTest {

    @Test
    void activeAndAllowPolicyState() {
        ApiKey unrestricted = new ApiKey("h", "p");
        assertThat(unrestricted.isActive(Instant.now())).isTrue();
        assertThat(unrestricted.getAllowPolicy()).isEqualTo(AllowPolicyKind.INHERIT);   // absent list = INHERIT

        ApiKey scoped = new ApiKey("h2", "p2");
        scoped.setAllowedModels(List.of("gpt-4o-mini"));
        scoped.setAllowPolicy(AllowPolicyKind.EXPLICIT);
        assertThat(scoped.getAllowedModels()).containsExactly("gpt-4o-mini");
        assertThat(scoped.getAllowPolicy()).isEqualTo(AllowPolicyKind.EXPLICIT);

        ApiKey revoked = new ApiKey("h3", "p3");
        revoked.setStatus(KeyStatus.REVOKED);
        assertThat(revoked.isActive(Instant.now())).isFalse();

        ApiKey suspended = new ApiKey("h4", "p4");
        suspended.setStatus(KeyStatus.SUSPENDED);
        assertThat(suspended.isActive(Instant.now())).isFalse();

        ApiKey expired = new ApiKey("h5", "p5");
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(expired.isActive(Instant.now())).isFalse();
    }
}
