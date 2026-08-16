package dev.pointsman.gateway.testkit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase-1 self-test + scaffold for the security guard mini-suite (review §G / NG-6). Tagged
 * {@code security-guard} so the real guards (SSRF, SQLi, secret-in-logs, prefix-collision, admin-authz —
 * Phase 2) form a runnable, fast, inner-loop group. This proves the negative-assertion primitives run and
 * actually assert; it deliberately tests NO real finding.
 */
@Tag("security-guard")
class SecurityGuardScaffoldTest {

    @Test
    void scaffoldRuns_theNegativeGuardPrimitivesHoldForSafeInputs() {
        SecurityGuard.assertRejected("demo hostile vector", true);
        SecurityGuard.assertNoSecretLeak("correlated via req-abc123 (no secret here)", "sk-live-supersecret");
        SecurityGuard.assertNoOutboundEffect("client-supplied base_url", 0L);
        SecurityGuard.assertNoCollision("keyA", "keyB", "bundle-A", "bundle-B");
    }

    @Test
    void theGuardsCanGoRed_provingTheyAreNotVacuous() {
        assertThatThrownBy(() ->
                SecurityGuard.assertNoSecretLeak("Authorization: Bearer sk-live-xyz failed", "sk-live-xyz"))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> SecurityGuard.assertNoOutboundEffect("base_url→169.254.169.254", 3L))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> SecurityGuard.assertNoCollision("k1", "k2", "same", "same"))
                .isInstanceOf(AssertionError.class);
    }
}
