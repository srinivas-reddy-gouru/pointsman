package io.illg.gateway.api.admin;

import io.illg.gateway.identity.App;
import io.illg.gateway.identity.AppRepository;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.IdentityAdminService.LimitSpec;
import io.illg.gateway.identity.Organization;
import io.illg.gateway.identity.OrganizationRepository;
import io.illg.gateway.identity.User;
import io.illg.gateway.identity.UserRepository;
import io.illg.gateway.tenancy.AdminAccount;
import io.illg.gateway.tenancy.AdminAccountRepository;
import io.illg.gateway.tenancy.BudgetReset;
import io.illg.gateway.tenancy.Role;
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
        properties = "illg.test.context-fork=budget-window-reject")
@ActiveProfiles("test")
class BudgetWindowRejectApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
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
                    .contains("illg.ratelimit.budget-window-millis");   // the message points at the real knob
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
    @DisplayName("M-WINDOW-PRESERVED: a stored window value survives a limits save untouched (never written, never nulled)")
    void storedWindowSurvivesALimitsSave() {
        // A pre-V21 operator-set value (planted directly — the API can no longer write it).
        Organization org = orgs.findById(orgId).orElseThrow();
        org.setBudgetWindow(BudgetReset.WEEKLY);
        orgs.save(org);
        App app = apps.findById(appId).orElseThrow();
        app.setBudgetWindow(BudgetReset.DAILY);
        apps.save(app);
        User user = users.findById(userId).orElseThrow();
        user.setBudgetWindow(BudgetReset.MONTHLY);
        users.save(user);

        // Ordinary limits saves (no window field) — must not touch the stored values.
        assertThat(put("/admin/organizations/" + orgId + "/limits", Map.of("max_budget", 900)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/apps/" + appId + "/limits", Map.of("max_budget", 90)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(put("/admin/users/" + userId + "/limits", Map.of("max_budget", 9)).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(orgs.findById(orgId).orElseThrow().getBudgetWindow())
                .as("org window preserved by omission").isEqualTo(BudgetReset.WEEKLY);
        assertThat(apps.findById(appId).orElseThrow().getBudgetWindow())
                .as("app window preserved by omission").isEqualTo(BudgetReset.DAILY);
        assertThat(users.findById(userId).orElseThrow().getBudgetWindow())
                .as("user window preserved by omission").isEqualTo(BudgetReset.MONTHLY);
        // and the budgets DID change — the save was real, only the window was untouched
        assertThat(orgs.findById(orgId).orElseThrow().getMaxBudget()).isEqualByComparingTo("900");
    }

    private ResponseEntity<Map<String, Object>> put(String path, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("admin", "pw").exchange("http://localhost:" + port + path,
                HttpMethod.PUT, new HttpEntity<>(body, h),
                new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
    }
}
