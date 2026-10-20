package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PF-AO-1 (V68, 20 Oct 2026): {@code accepted_response_models} round-trips through every door that owns a model row -
 * create, conditional edit (absent preserves, explicit list replaces), the registry snapshot the router reads, export and
 * import - and a malformed, oversized or cross-model list is refused deterministically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pointsman.test.context-fork=accepted-response-models"})
@ActiveProfiles("test")
class AcceptedResponseModelsAdminTest {

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired AdminAccountRepository accounts;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    @Autowired RegistryModelRepository models;
    @Autowired RegistryProviderRepository providers;
    @Autowired RegistryVersionRepository versions;
    @Autowired dev.pointsman.gateway.registry.ModelRegistry registry;

    record Reply(int status, JsonNode body) { }

    @BeforeEach
    void seed() throws Exception {
        models.deleteAll();
        providers.deleteAll();
        accounts.deleteAll();
        accounts.save(new AdminAccount("root", passwords.encode("pw"), Role.ADMIN));
        if (versions.findById(1).isEmpty()) {
            var c = RegistryVersion.class.getDeclaredConstructor();
            c.setAccessible(true);
            versions.save(c.newInstance());
        }
        Reply p = call("POST", "providers", "{\"name\":\"fake\",\"adapter_type\":\"openai_compatible\","
                + "\"base_url\":\"http://127.0.0.1:9\",\"credential_ref\":\"env:PATH\",\"timeout_ms\":1234,\"enabled\":true}");
        assertThat(p.status()).as(p.body().toString()).isEqualTo(201);
    }

    Reply call(String method, String path, String body) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/registry/" + path))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("root:pw".getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> res = HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), res.body().isBlank() ? json.createObjectNode() : json.readTree(res.body()));
    }

    Reply create(String accepted) throws Exception {
        return call("POST", "models", "{\"provider_name\":\"fake\",\"model_id\":\"gpt-row\",\"input_per1k\":1,\"output_per1k\":2,"
                + "\"enabled\":true" + (accepted == null ? "" : ",\"accepted_response_models\":" + accepted) + "}");
    }

    @Test
    void createReadEditAndTheRoutersSnapshotAgree() throws Exception {
        Reply created = create("[\"gpt-row-2026-10-01\"]");
        assertThat(created.status()).as(created.body().toString()).isEqualTo(201);
        assertThat(created.body().get("accepted_response_models")).containsExactly(json.valueToTree("gpt-row-2026-10-01"));
        assertThat(registry.snapshot().models().get("gpt-row").acceptedResponseIds())
                .as("the canonical id is always accepted, plus the declared extra").containsExactly("gpt-row", "gpt-row-2026-10-01");
        String path = "models/" + created.body().path("id").asText();
        Reply toggled = call("PATCH", path, "{\"expected_revision\":\"" + created.body().path("revision").asText()
                + "\",\"enabled\":false}");
        assertThat(toggled.status()).as(toggled.body().toString()).isEqualTo(200);
        assertThat(toggled.body().get("accepted_response_models")).as("an absent field preserves").hasSize(1);
        // re-enabled in the same edit: with no enabled row left the registry keeps its last good snapshot (by design)
        Reply replaced = call("PATCH", path, "{\"expected_revision\":\"" + toggled.body().path("revision").asText()
                + "\",\"enabled\":true,\"accepted_response_models\":[]}");
        assertThat(replaced.status()).isEqualTo(200);
        assertThat(replaced.body().get("accepted_response_models")).isEmpty();
        assertThat(registry.snapshot().models().get("gpt-row").acceptedResponseIds()).containsExactly("gpt-row");
    }

    @Test
    void anAbsentListIsTheExactDefault() throws Exception {
        Reply created = create(null);
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body().get("accepted_response_models")).isEmpty();
        assertThat(registry.snapshot().models().get("gpt-row").acceptedResponseIds()).containsExactly("gpt-row");
    }

    @Test
    void malformedOversizedDuplicateCanonicalAndCrossModelListsAreRefused() throws Exception {
        assertThat(call("POST", "models", "{\"provider_name\":\"fake\",\"model_id\":\"other-row\",\"aliases\":[\"other-alias\"],"
                + "\"input_per1k\":1,\"output_per1k\":2,\"enabled\":true}").status()).isEqualTo(201);
        String seventeen = json.writeValueAsString(java.util.stream.IntStream.rangeClosed(1, 17).mapToObj(i -> "id-" + i).toList());
        for (String bad : List.of("[\"gpt-row-*\"]", "[\"has space\"]", "[\"" + "x".repeat(97) + "\"]", seventeen,
                "[\"dup\",\"dup\"]", "[\"gpt-row\"]", "[\"other-row\"]", "[\"other-alias\"]", "[null]")) {
            Reply r = create(bad);
            assertThat(r.status()).as(bad + " -> " + r.body()).isEqualTo(400);
            assertThat(r.body().toString()).contains("accepted_response_models");
        }
        assertThat(models.findAll()).hasSize(1);
    }

    @Test
    void exportAndImportRoundTripTheList() throws Exception {
        assertThat(create("[\"gpt-row-2026-10-01\"]").status()).isEqualTo(201);
        Reply export = call("GET", "export", "");
        assertThat(export.status()).isEqualTo(200);
        JsonNode exported = export.body();
        JsonNode row = null;
        for (JsonNode m : exported.get("models")) {
            if (m.path("model_id").asText().equals("gpt-row")) row = m;
        }
        assertThat(row).isNotNull();
        assertThat(row.get("accepted_response_models")).hasSize(1);
        Reply same = call("POST", "import?dry_run=true", exported.toString());
        assertThat(same.status()).as(same.body().toString()).isEqualTo(200);
        assertThat(same.body().path("plan").path("updates").asInt()).as("a round trip is no change").isZero();
        ((ObjectNode) row).set("accepted_response_models", json.valueToTree(List.of("gpt-row-2026-11-01")));
        Reply changed = call("POST", "import", exported.toString());
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        assertThat(changed.body().path("plan").path("updates").asInt()).isEqualTo(1);
        assertThat(models.findAll().stream().filter(m -> m.getModelId().equals("gpt-row")).findFirst().orElseThrow()
                .getAcceptedResponseModels()).containsExactly("gpt-row-2026-11-01");
    }
}
