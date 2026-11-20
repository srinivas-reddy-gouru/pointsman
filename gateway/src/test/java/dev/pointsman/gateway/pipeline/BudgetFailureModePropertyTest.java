package dev.pointsman.gateway.pipeline;

import dev.pointsman.gateway.ratelimit.BudgetFailureMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code pointsman.budget.failure-mode} (September 2026 review, G10, ruling R9). The default lives
 * once, on the enum; a value that is not a member REFUSES THE BOOT instead of falling back, which
 * is the opposite of how the two resolution placeholders beside it behave and is deliberate: this
 * one decides whether unverifiable spend is admitted, and an operator who typed {@code denied}
 * must not silently get {@code allow}'s behaviour under a name they believe means the opposite.
 */
class BudgetFailureModePropertyTest {

    @ParameterizedTest(name = "\"{0}\" is the shipped default, deny")
    @ValueSource(strings = {"", "   "})
    void blankIsTheDefault(String configured) {
        assertThat(RequestAdmission.parseFailureMode(configured)).isEqualTo(BudgetFailureMode.DENY);
    }

    @Test
    @DisplayName("absent is the shipped default too")
    void absentIsTheDefault() {
        assertThat(RequestAdmission.parseFailureMode(null)).isEqualTo(BudgetFailureMode.DENY);
    }

    @ParameterizedTest(name = "\"{0}\" parses")
    @ValueSource(strings = {"allow", "ALLOW", " Allow ", "deny", "DENY", "Deny"})
    void bothMembersParseInAnyCase(String configured) {
        assertThat(RequestAdmission.parseFailureMode(configured))
                .isEqualTo(configured.trim().equalsIgnoreCase("allow")
                        ? BudgetFailureMode.ALLOW : BudgetFailureMode.DENY);
    }

    @ParameterizedTest(name = "\"{0}\" refuses the boot by name")
    @ValueSource(strings = {"denied", "open", "closed", "true", "soft", "strict"})
    void anythingElseRefusesTheBootAndSaysWhat(String configured) {
        assertThatThrownBy(() -> RequestAdmission.parseFailureMode(configured))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.budget.failure-mode")
                .hasMessageContaining("'allow' or 'deny'")
                .hasMessageContaining(configured);
    }
}
