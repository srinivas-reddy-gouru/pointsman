package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.identity.UserRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.BudgetReset;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V21 config-surface cleanup — the {@code budget_window} write surface. The per-level window was the
 * residual half of the 2a lying control: the UI was fixed in 2b (read-only badge), but the API kept
 * accepting {@code budget_window}, returning 200, storing a value nothing reads. Pins:
 *
 * <ul>
 *   <li><b>M-WINDOW-REJECTED</b> — the entity-limit PUTs return 400 on a present {@code budget_window},
 *       naming why (the engine window is global). A 200 that does nothing IS the lie; loud beats
 *       silently-ignored. Mutation: drop the reject guard (accept it) → red.</li>
 *   <li><b>M-WINDOW-PRESERVED</b> — a limits save never touches the stored column: a pre-existing
 *       operator-set value survives an ordinary limits PUT untouched (2b's nulling concern, handled
 *       structurally by not writing the column at all). Mutation: null/write it on save → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=budget-window-reject")
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class BudgetWindowRejectApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;

    private UUID orgId, appId, userId;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgId = identityAdmin.createOrganization("Acme", LimitSpec.NONE).getId();
        appId = identityAdmin.createApp(orgId, "Billing", LimitSpec.NONE).getId();
        userId = identityAdmin.createUser(orgId, appId, "u@acme.dev", LimitSpec.NONE).getId();
    }

    @Test
    @DisplayName("M-WINDOW-REJECTED: org/app/user limit PUTs 400 a present budget_window, naming the global window")
    void windowIsRejectedLoudly() {
        for (String path : new String[]{
                "/admin/organizations/" + orgId + "/limits",
                "/admin/apps/" + appId + "/limits",
                "/admin/users/" + userId + "/limits"}) {
            ResponseEntity<Map<String, Object>> r = put(path, Map.of("max_budget", 100, "budget_window", "WEEKLY"));
            assertThat(r.getStatusCode()).as("%s must reject budget_window", path).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(r.getBody().toString())
                    .contains("budget_window")
                    .contains("rides the budget rule");   // the post-flip reason: the window is the rule's own
        }
    }

    @Test
    @DisplayName("a window-less limits PUT still succeeds (the common path is untouched)")
    void ordinarySaveStillWorks() {
        assertThat(put("/admin/organizations/" + orgId + "/limits", Map.of("max_budget", 100)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/apps/" + appId + "/limits", Map.of("max_budget", 50)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/users/" + userId + "/limits", Map.of("max_budget", 20)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("M-WINDOW-PRESERVED: a stored window survives a limits save untouched - it lives on the RULE now, and updates re-write it as-is")
    void storedWindowSurvivesALimitsSave() {
        // Plant windows AS RULE WINDOWS (where they live since the columns retired) by writing
        // budgets first, then re-shaping each rule's stored window directly.
        assertThat(put("/admin/organizations/" + orgId + "/limits", Map.of("max_budget", 800)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/apps/" + appId + "/limits", Map.of("max_budget", 80)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/users/" + userId + "/limits", Map.of("max_budget", 8)).getStatusCode()).isEqualTo(HttpStatus.OK);
        setRuleWindow("org", orgId, "WEEK", 1);
        setRuleWindow("app", appId, "DAY", null);
        setRuleWindow("user", userId, "MONTH", 1);

        // Ordinary limits saves (no window field) — must not touch the stored windows.
        assertThat(put("/admin/organizations/" + orgId + "/limits", Map.of("max_budget", 900)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/apps/" + appId + "/limits", Map.of("max_budget", 90)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/users/" + userId + "/limits", Map.of("max_budget", 9)).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(ruleWindowUnit("org", orgId)).as("org window preserved by omission").isEqualTo("WEEK");
        assertThat(ruleWindowUnit("app", appId)).as("app window preserved by omission").isEqualTo("DAY");
        assertThat(ruleWindowUnit("user", userId)).as("user window preserved by omission").isEqualTo("MONTH");
        // and the budgets DID change — the save was real, only the window was untouched
        assertThat(ruleBudget("org", orgId)).isEqualByComparingTo("900");
    }

    private void setRuleWindow(String level, java.util.UUID rowId, String unit, Integer day) {
        jdbc.update("update limit_rules set window_unit = ?, anchor_day = ? where id = ?",
                unit, day, dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId));
    }

    private String ruleWindowUnit(String level, java.util.UUID rowId) {
        return jdbc.queryForObject("select window_unit from limit_rules where id = ?", String.class,
                dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId));
    }

    private java.math.BigDecimal ruleBudget(String level, java.util.UUID rowId) {
        return jdbc.queryForObject("select budget from limit_rules where id = ?", java.math.BigDecimal.class,
                dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId));
    }

    private ResponseEntity<Map<String, Object>> put(String path, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("admin", "pw").exchange("http://localhost:" + port + path,
                HttpMethod.PUT, new HttpEntity<>(body, h),
                new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
    }
}
