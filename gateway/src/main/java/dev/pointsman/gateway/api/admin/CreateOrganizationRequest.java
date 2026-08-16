package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;

/**
 * Body for {@code POST /admin/organizations}. {@code max_budget} is optional (null = unlimited) and is
 * enforced over the engine's configured budget window. Deliberately no {@code budget_window} field:
 * per-scope reset windows are not enforced by the engine yet, and an accepted-but-inert knob would be
 * worse than none (v0.2 roadmap).
 */
public record CreateOrganizationRequest(
        @NotBlank(message = "name must not be blank")
        String name,

        @JsonProperty("max_budget")
        BigDecimal maxBudget
) {
}
