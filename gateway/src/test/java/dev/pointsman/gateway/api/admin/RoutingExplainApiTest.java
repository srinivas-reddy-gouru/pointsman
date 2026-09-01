package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /admin/routing/explain} through the real Spring context: ADMIN reject-gated,
 * 404 for a model the registry does not know (the ladder never walks for it), and the wire
 * shape end-to-end - rungs in the walk's order with the 1.5 label verbatim, live health flags
 * per entry, the down-hypothesis echoed and composed into {@code standing}, and the reach
 * moving under a hypothesis. Writes the registry through the admin door, so it forks its own
 * context (the registry-wire-format precedent).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=routing-explain")
@ActiveProfiles("test")
class RoutingExplainApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired RegistryModelRepository models;
    @Autowired RegistryProviderRepository providers;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        models.deleteAll();
        providers.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));

        post("/admin/registry/providers", """
                {"name":"exp-prov","adapter_type":"openai_compatible",
                 "base_url":"http://localhost:9","credential_ref":"env:EXP_PROV_KEY"}""");
        // the chain target first - the registry refuses a dangling fallback_model edge
        post("/admin/registry/models", """
                {"provider_name":"exp-prov","model_id":"exp-mini","family":"exp-family",
                 "enabled":true,"capabilities":{}}""");
        post("/admin/registry/models", """
                {"provider_name":"exp-prov","model_id":"exp-turbo","family":"exp-family",
                 "enabled":true,"capabilities":{}}""");
        post("/admin/registry/models", """
                {"provider_name":"exp-prov","model_id":"exp-4o","family":"exp-family",
                 "fallback_model":"exp-mini",
                 "enabled":true,"capabilities":{}}""");
    }

    @Test
    @DisplayName("the walk end-to-end: rung labels verbatim (1.5 included), chain then family, reach at rung 1")
    void explainsTheWalk() {
        Map<String, Object> res = get("admin", "/admin/routing/explain?model=exp-4o").getBody();
        assertThat(res.get("model")).isEqualTo("exp-4o");
        assertThat(res.get("view")).isEqualTo("serviceable");
        assertThat(res.get("exhausted")).isEqualTo(false);
        assertThat(res.get("reaches_rung")).isEqualTo("1");

        List<Map<String, Object>> rungs = rungs(res);
        assertThat(rungs).extracting(r -> r.get("label"))
                .containsExactly("1", "1.5", "2", "3", "4", "5");
        assertThat(entriesOf(rungs.get(0))).extracting(e -> e.get("deployment"))
                .contains("exp-prov:exp-4o");
        assertThat(entriesOf(rungs.get(1))).extracting(e -> e.get("model"))
                .as("the declared chain").containsExactly("exp-mini");
        assertThat(entriesOf(rungs.get(2))).extracting(e -> e.get("model"))
                .as("family minus earlier rungs").containsExactly("exp-turbo");

        Map<String, Object> primary = entriesOf(rungs.get(0)).get(0);
        assertThat(primary.get("breaker")).isEqualTo("CLOSED");
        assertThat(primary.get("on_cooldown")).isEqualTo(false);
        assertThat(primary.get("standing")).isEqualTo(true);
    }

    @Test
    @DisplayName("the down hypothesis is echoed, composed into standing, and moves the reach to exhaustion")
    void hypothesisComposesIntoStanding() {
        Map<String, Object> res = get("admin",
                "/admin/routing/explain?model=exp-4o&down=exp-prov").getBody();
        assertThat(res.get("down_hypothesis")).isEqualTo(List.of("exp-prov"));

        Map<String, Object> primary = entriesOf(rungs(res).get(0)).get(0);
        assertThat(primary.get("hypothetically_down")).isEqualTo(true);
        assertThat(primary.get("breaker")).as("the live read is still reported raw").isEqualTo("CLOSED");
        assertThat(primary.get("standing")).isEqualTo(false);

        // every deployment lives on exp-prov: downing it exhausts the whole ladder
        assertThat(res.get("reaches_rung")).isNull();
        assertThat(res.get("exhausted")).isEqualTo(true);
    }

    @Test
    @DisplayName("ADMIN reject-gated; missing model → 400; unknown model → 404 with the reason")
    void gateAndValidation() {
        assertThat(get("viewer", "/admin/routing/explain?model=exp-4o").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("admin", "/admin/routing/explain").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("admin", "/admin/routing/explain?model=never-heard-of-it").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private void post(String path, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> res = rest.withBasicAuth("admin", "pw")
                .postForEntity("http://localhost:" + port + path, new HttpEntity<>(body, h), String.class);
        assertThat(res.getStatusCode().is2xxSuccessful())
                .as("seed %s: %s", path, res.getBody()).isTrue();
    }

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(
                "http://localhost:" + port + path, HttpMethod.GET, HttpEntity.EMPTY,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rungs(Map<String, Object> res) {
        return (List<Map<String, Object>>) res.get("rungs");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entriesOf(Map<String, Object> rung) {
        return (List<Map<String, Object>>) rung.get("entries");
    }
}
