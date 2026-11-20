package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.retention.RetentionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retention-c — THE COUPLING PIN: the guardrail retention floors are DERIVED from the health
 * endpoint's maximum offered window, and this test pins the relationship rather than the numbers
 * — it reads {@link OpsGuardrailHealthController#MAX_WINDOW_HOURS} instead of restating 720.
 *
 * <p>The failure mode this closes: someone raises the endpoint's max window (say, to 90 days) for
 * a perfectly good reason, and the floors silently stop clearing it — recreating the lying surface
 * (a page offering a window whose evidence was deleted) with nobody having touched retention at
 * all. With this pin, raising the window REDDENS, and whoever raises it must raise the floors
 * deliberately. The reflective-preservation instinct, applied to a pair of constants: close the
 * category for values that don't exist yet.
 */
class RetentionWindowCouplingTest {

    @Test
    @DisplayName("every guardrail retention floor clears the health endpoint's maximum offered window — read, not restated")
    void floorsClearTheOfferedWindow() {
        int windowDays = OpsGuardrailHealthController.MAX_WINDOW_HOURS / 24;

        assertThat(RetentionService.GUARDRAIL_WINDOW_FLOOR_DAYS)
                .as("flag/degraded floor vs the offered window — purging inside an offered window "
                        + "makes the page lie by omission in the reassuring direction")
                .isGreaterThanOrEqualTo(windowDays);
        assertThat(RetentionService.GUARDRAIL_COMPLIANCE_FLOOR_DAYS)
                .as("the compliance floor trivially clears it today; pinned so it stays true")
                .isGreaterThanOrEqualTo(windowDays);
    }
}
