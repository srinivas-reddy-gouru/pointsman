package dev.pointsman.gateway.retention;

import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Retention-b1 — the effective projection's three cap states (the two-effectives law's server
 * half, owned by the SAME service that owns the purge rule), plus the ceiling's boot sanity.
 * Uncapped is the state an implementation forgets: {@code cap ≤ 0} → the tenant value governs
 * alone, {@code capped:false}, {@code capDays} null — never a fabricated cap.
 */
class RetentionProjectionTest {

    private RetentionService service(int cap, int tenantDefault, int max) {
        return new RetentionService(mock(org.springframework.jdbc.core.JdbcTemplate.class),
                new SimpleMeterRegistry(), new RateLimitProperties(),
                tenantDefault, 730, cap, 10_000, false, 365, 90, 90, max, 30);
    }

    @Test
    @DisplayName("cap bites: cap 30 < tenant 365 → effective 30, capped, cap named")
    void capBites() {
        var d = service(30, 365, 3650).effectiveDecisionRetention(365);
        assertThat(d.days()).isEqualTo(30);
        assertThat(d.capped()).isTrue();
        assertThat(d.capDays()).isEqualTo(30);
    }

    @Test
    @DisplayName("cap slack: cap 400 ≥ tenant 365 → the tenant value, not capped, cap still named")
    void capSlack() {
        var d = service(400, 365, 3650).effectiveDecisionRetention(365);
        assertThat(d.days()).isEqualTo(365);
        assertThat(d.capped()).isFalse();
        assertThat(d.capDays()).isEqualTo(400);
    }

    @Test
    @DisplayName("uncapped (cap ≤ 0): the tenant value governs alone — capped false, cap NULL, never fabricated")
    void uncapped() {
        var d = service(0, 365, 3650).effectiveDecisionRetention(365);
        assertThat(d.days()).isEqualTo(365);
        assertThat(d.capped()).isFalse();
        assertThat(d.capDays()).isNull();
    }

    @Test
    @DisplayName("a null configured flows through the default before the cap — the defaulted org caps too")
    void defaultedFlowsThroughTheCap() {
        var d = service(30, 365, 3650).effectiveDecisionRetention(null);
        assertThat(d.days()).isEqualTo(30);
        assertThat(d.capped()).isTrue();
    }

    @Test
    @DisplayName("ceiling boot sanity: max below the floor refuses; a default above the max refuses")
    void ceilingBootSanity() {
        assertThatThrownBy(() -> service(30, 365, 29))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tenant-max-days");
        assertThatThrownBy(() -> service(30, 400, 365))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds").hasMessageContaining("tenant-max-days");
    }
}
