package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.LimitClamp;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 2b — the per-row effective the set/effective column reads. It is computed SERVER-side by the same
 * {@link LimitClamp} the write clamp uses (one resolver, no drift), and the page resolves its shared parent
 * <b>once</b>, not per row. Pins:
 * <ul>
 *   <li><b>effective-from-server</b>: each app row carries {@code effective_limits} with the correct
 *       set / effective (min-wins) / ceiling / ceiling_source — the client never recomputes a min.</li>
 *   <li><b>O(page)</b>: the list endpoint calls {@link LimitClamp#ceilingFor} exactly ONCE for the page,
 *       regardless of row count (the shared-parent walk), then folds per row.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=hierarchy-effective")
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class HierarchyEffectiveListTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @SpyBean LimitClamp limitClamp;

    private UUID orgA;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgA = createOrg("Acme");
        // Create the apps BEFORE the org is capped — the "over" app ($500) is legal now (no org ceiling yet).
        createApp(orgA, "under", Map.of("max_budget", 200));     // set < ceiling → effective 200
        createApp(orgA, "over", Map.of("max_budget", 500));      // set stays $500 …
        createApp(orgA, "inherit", Map.of());                    // no set → inherits
        // …then TIGHTEN the org to $300 — the clamp checks at write-time, not retroactively, so the "over"
        // app keeps its stale-high $500 set and its effective becomes $300 (the parent now binds).
        putLimits("/admin/organizations/" + orgA + "/limits", Map.of("max_budget", 300));   // org ceiling $300
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("each app row carries the server-resolved effective; the page walks the ceiling ONCE (O(page))")
    void effectiveIsServerResolvedAndOncePerPage() {
        Mockito.clearInvocations(limitClamp);   // ignore the ceilingFor calls the seeding clamp made

        Map<String, Object> body = get("/admin/organizations/" + orgA + "/apps").getBody();
        var items = (List<Map<String, Object>>) body.get("items");
        assertThat(items).hasSize(3);

        for (Map<String, Object> app : items) {
            Map<String, Object> budget = (Map<String, Object>) ((Map<String, Object>) app.get("effective_limits")).get("budget_usd");
            switch ((String) app.get("name")) {
                case "under" -> {   // set 200 ≤ ceiling 300 → effective 200, no tightening
                    assertThat(num(budget.get("set"))).isEqualTo(200);
                    assertThat(num(budget.get("effective"))).isEqualTo(200);
                }
                case "over" -> {    // set 500 > ceiling 300 → effective 300, org binds
                    assertThat(num(budget.get("set"))).isEqualTo(500);
                    assertThat(num(budget.get("effective"))).isEqualTo(300);
                    assertThat(budget.get("ceiling_source")).isEqualTo("org");
                }
                case "inherit" -> { // no own cap → inherits the org's 300
                    assertThat(budget.get("set")).isNull();
                    assertThat(num(budget.get("effective"))).isEqualTo(300);
                    assertThat(budget.get("ceiling_source")).isEqualTo("org");
                }
                default -> { }
            }
        }

        // O(page): ONE shared-parent walk for the whole page, not one per row.
        Mockito.verify(limitClamp, Mockito.times(1)).ceilingFor(Mockito.any(), Mockito.any(), Mockito.any());
    }

    private static int num(Object o) { return ((Number) o).intValue(); }

    // ── helpers ──
    private UUID createOrg(String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private void createApp(UUID orgId, String name, Map<String, Object> limits) {
        Map<String, Object> body = new java.util.HashMap<>(limits);
        body.put("name", name);
        rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/organizations/" + orgId + "/apps"), body, Map.class);
    }

    private void putLimits(String path, Map<String, Object> body) {
        rest.withBasicAuth("admin", "pw").exchange(url(path), org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(body), Map.class);
    }

    @SuppressWarnings("rawtypes")
    private org.springframework.http.ResponseEntity<Map> get(String path) {
        return rest.withBasicAuth("admin", "pw").getForEntity(url(path), Map.class);
    }

    private String url(String p) { return "http://localhost:" + port + p; }
}
