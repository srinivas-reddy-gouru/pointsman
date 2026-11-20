package dev.pointsman.gateway.testkit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase-1 ADVERSARIAL(security)-axis tooling — the negative-assertion primitives for a guard suite that
 * <b>proves a vulnerability class is architecturally absent</b>, so a future change can't reintroduce it
 * silently (review §G / NG-6). These are fast, pure assertions (no external deps) and belong in the inner
 * loop, tagged {@code security-guard}. The individual guards (client {@code base_url} → zero outbound probe,
 * SQL-metachar auth header → clean 401, no secret in logs, prefix-colliding keys → different bundles,
 * data-plane key → admin route → 403) are Phase-2 work; this is only the structure + its self-test.
 */
public final class SecurityGuard {

    private SecurityGuard() { }

    /** A hostile vector must be rejected / have no effect. The core negative-guard primitive. */
    public static void assertRejected(String vector, boolean wasRejected) {
        assertThat(wasRejected)
                .as("security guard: hostile vector '%s' must be rejected / absent", vector)
                .isTrue();
    }

    /** No output (log line, error body, header) may contain a full secret. */
    public static void assertNoSecretLeak(String output, String secret) {
        assertThat(output)
                .as("security guard: output must not leak the full secret")
                .doesNotContain(secret);
    }

    /** A client-supplied destination/sink must cause ZERO outbound effect (SSRF guard shape). */
    public static void assertNoOutboundEffect(String vector, long outboundProbeCount) {
        assertThat(outboundProbeCount)
                .as("security guard: client-supplied vector '%s' must cause ZERO outbound probes", vector)
                .isZero();
    }

    /** Two distinct secrets must never resolve to the same identity (prefix-collision guard shape). */
    public static void assertNoCollision(String a, String b, Object resolvedA, Object resolvedB) {
        assertThat(resolvedA)
                .as("security guard: distinct secrets '%s' / '%s' must resolve to DIFFERENT identities", a, b)
                .isNotEqualTo(resolvedB);
    }
}
