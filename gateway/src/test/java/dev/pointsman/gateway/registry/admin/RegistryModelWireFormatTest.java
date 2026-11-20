package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F3 — the model endpoint's WIRE FORMAT, pinned (nothing asserted it before, which is how the
 * camelCase inconsistency survived): {@code /admin/registry/models} serializes snake_case,
 * uniform with the rest of {@code /admin/**}. Raw-string assertions on the actual response body —
 * deliberately NOT deserialized through the same DTO, which would tautologically pass under any
 * naming strategy.
 *
 * <p>Mutation: remove {@code @JsonNaming} from {@link RegistryModelResponse} → the create/read
 * assertions redden (fields come back camelCase). Remove it from {@link RegistryModelRequest} →
 * the snake_case request body stops binding ({@code provider_name} lands null → 400/404) → red.
 *
 * <p>Digit caveat, pinned on purpose: Jackson's SNAKE_CASE does not split before digits, so the
 * pricing fields are {@code input_per1k}/{@code output_per1k} — not {@code input_per_1k}.
 *
 * <p>OWN Spring context (the marker property below forks the context-cache key): creating a
 * registry row over HTTP bumps {@code registry_version} and reloads the {@link
 * dev.pointsman.gateway.registry.ModelRegistry} snapshot to DB-truth — in the SHARED cached context
 * that evicts the yaml-seeded models out from under every later /v1/models test
 * (ModelsControllerTest went red exactly this way). No other test boots the full app AND writes
 * the registry; if one ever does, it needs its own context too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=registry-wire-format")
@ActiveProfiles("test")
class RegistryModelWireFormatTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository accounts;
    @Autowired
    RegistryModelRepository models;
    @Autowired
    RegistryProviderRepository providers;
    @Autowired
    PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        models.deleteAll();
        providers.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("root", passwordEncoder.encode("pw"), Role.ADMIN));
    }

    private TestRestTemplate admin() {
        return rest.withBasicAuth("root", "pw");
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpEntity<String> json(String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, h);
    }

    @Test
    void modelWireFormatIsSnakeCaseEndToEnd() {
        // a provider to hang the model off (provider DTOs were snake_case already)
        ResponseEntity<String> provider = admin().postForEntity(url("/admin/registry/providers"),
                json("""
                        {"name":"pin-prov","adapter_type":"openai_compatible",
                         "base_url":"http://localhost:9","credential_ref":"env:PIN_PROV_KEY"}"""),
                String.class);
        assertThat(provider.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // The retired field is REFUSED at the wire with the reason - not silently dropped by
        // Jackson leniency (the dead-patterns finding: an accepted no-op control is a lie).
        ResponseEntity<String> refused = admin().postForEntity(url("/admin/registry/models"),
                json("""
                        {"provider_name":"pin-prov","model_id":"pin-model","input_per1k":0.001,
                         "routing_patterns":["^pin-"],"enabled":true,"capabilities":{}}"""),
                String.class);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody()).contains("retired");

        // WRITE binds snake_case (mutation on the request record reddens here: provider_name → null)
        // - including the cache-rate pair, whose spelling carries the documented digit trap:
        // cache_read_per1k, NOT cache_read_per_1k (Jackson SNAKE_CASE does not split before
        // digits), while the DB column is cache_read_per_1k. The admin door is the only writer.
        ResponseEntity<String> created = admin().postForEntity(url("/admin/registry/models"),
                json("""
                        {"provider_name":"pin-prov","model_id":"pin-model","input_per1k":0.001,
                         "output_per1k":0.002,"context_window":128000,"max_output":4096,
                         "cache_read_per1k":0.0001,"cache_write_per1k":0.00125,
                         "fallback_model":null,"enabled":true,
                         "capabilities":{}}"""),
                String.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody())
                .as("the declared cache rates land on the row and read back, snake_case")
                .contains("\"cache_read_per1k\":0.0001")
                .contains("\"cache_write_per1k\":0.00125")
                .doesNotContain("cache_read_per_1k");

        // READ serializes snake_case — raw-string keys, so a naming drift can't hide
        String body = created.getBody();
        assertThat(body)
                .contains("\"provider_name\"")
                .contains("\"model_id\"")
                .contains("\"input_per1k\"")     // digit caveat: NOT input_per_1k
                .contains("\"output_per1k\"")
                .contains("\"context_window\"")
                .contains("\"max_output\"")
                .contains("\"fallback_model\"")
                .contains("\"created_at\"")
                .contains("\"updated_at\"");
        assertThat(body)
                .as("no camelCase remnant may survive on the wire")
                .doesNotContain("\"providerName\"")
                .doesNotContain("\"modelId\"")
                .doesNotContain("\"inputPer1k\"")
                .doesNotContain("\"routingPatterns\"")
                .doesNotContain("\"createdAt\"");

        // and the listing serializes identically
        String listing = admin().getForEntity(url("/admin/registry/models"), String.class).getBody();
        assertThat(listing).contains("\"model_id\":\"pin-model\"").doesNotContain("\"modelId\"");
    }

    @Test
    void kimiThinkingModeBindsPersistsAndSerializesWithoutARequestOverride() {
        ResponseEntity<String> provider = admin().postForEntity(url("/admin/registry/providers"),
                json("""
                        {"name":"kimi","adapter_type":"openai_compatible",
                         "base_url":"http://localhost:9","credential_ref":"env:KIMI_TEST_KEY"}"""),
                String.class);
        assertThat(provider.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String model = """
                {"provider_name":"kimi","model_id":"kimi-k2.6","input_per1k":0.001,
                 "output_per1k":0.002,"enabled":true,
                 "capabilities":{"thinking_mode":"disabled"}}""";
        ResponseEntity<String> created = admin().postForEntity(url("/admin/registry/models"),
                json(model), String.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody()).contains("\"thinking_mode\":\"disabled\"");
        assertThat(models.findAll()).singleElement().satisfies(row ->
                assertThat(row.getCapabilities()).containsEntry("thinking_mode", "disabled"));
        assertThat(admin().getForEntity(url("/admin/registry/models"), String.class).getBody())
                .contains("\"thinking_mode\":\"disabled\"");

        ResponseEntity<String> invalid = admin().postForEntity(url("/admin/registry/models"),
                json(model.replace("disabled", "auto")), String.class);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalid.getBody()).contains("thinking_mode");
    }
}
