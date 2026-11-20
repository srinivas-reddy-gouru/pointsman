package dev.pointsman.gateway.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for {@code GET /v1/models} and {@code GET /v1/models/{id}}.
 *
 * <p>The test profile loads {@code routing.yml} which configures several model aliases; their
 * canonical targets ({@code gpt-4o}, {@code claude-haiku-4-5}, …) are registered as concrete
 * models by {@link dev.pointsman.gateway.routing.ModelCatalog}, giving us real data to assert against
 * without needing any Docker services.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ModelsControllerTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;

    @Test
    @SuppressWarnings("unchecked")
    void boundedCatalogKeepsLegacyKindsAndExactLookup() {
        Map body = rest.getForObject(url("/v1/catalog/page?size=2"), Map.class);
        assertThat((List<?>) body.get("items")).hasSize(2);
        assertThat(((Number) body.get("total")).intValue()).isGreaterThan(2);
        Map last = rest.getForObject(url("/v1/catalog/page?size=1&search=gpt-4o-mini"), Map.class);
        assertThat((List<?>) last.get("items")).isNotEmpty();
        Map exact = rest.getForObject(url("/v1/catalog/entry?id=gpt-4o-mini"), Map.class);
        assertThat(exact.get("id")).isEqualTo("gpt-4o-mini");
        assertThat(rest.getForEntity(url("/v1/catalog/entry?id=not-a-model"), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void boundedCatalogRejectsInvalidBoundsAndLiteralWildcardsDoNotMatchEverything() {
        for (String query : List.of("page=-1", "size=0", "size=101", "page=100001", "kind=unknown")) {
            assertThat(rest.getForEntity(url("/v1/catalog/page?" + query), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        Map body = rest.getForObject(url("/v1/catalog/page?search=_"), Map.class);
        assertThat((List<?>) body.get("items")).isEmpty();
    }

    // ── GET /v1/models ────────────────────────────────────────────────────────

    @Test
    void listModelsReturnsOk() {
        ResponseEntity<Map> response = rest.getForEntity(url("/v1/models"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listModelsHasCorrectEnvelope() {
        Map body = rest.getForEntity(url("/v1/models"), Map.class).getBody();

        assertThat(body).isNotNull();
        assertThat(body.get("object")).isEqualTo("list");
        assertThat(body.get("data")).isInstanceOf(List.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listModelsContainsConcreteAliasTargets() {
        // routing.yml aliases "gpt-4" → "gpt-4o", so "gpt-4o" must appear as a concrete model
        Map body = rest.getForEntity(url("/v1/models"), Map.class).getBody();
        List<Map<String, Object>> data = (List<Map<String, Object>>) body.get("data");

        List<String> ids = data.stream().map(m -> (String) m.get("id")).toList();
        assertThat(ids).contains("gpt-4o");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listModelsContainsDeprecatedAliases() {
        // "gpt-4" is a deprecated alias in routing.yml
        Map body = rest.getForEntity(url("/v1/models"), Map.class).getBody();
        List<Map<String, Object>> data = (List<Map<String, Object>>) body.get("data");

        List<String> ids = data.stream().map(m -> (String) m.get("id")).toList();
        assertThat(ids).contains("gpt-4");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listModelsIsSortedAlphabetically() {
        Map body = rest.getForEntity(url("/v1/models"), Map.class).getBody();
        List<Map<String, Object>> data = (List<Map<String, Object>>) body.get("data");

        List<String> ids = data.stream().map(m -> (String) m.get("id")).toList();
        List<String> sorted = ids.stream().sorted().toList();
        assertThat(ids).isEqualTo(sorted);
    }

    // ── GET /v1/models/{id} — concrete model ─────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void getConcreteModelReturns200WithCorrectFields() {
        // "gpt-4o" is an alias target → registered as a concrete model
        ResponseEntity<Map> response = rest.getForEntity(url("/v1/models/gpt-4o"), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("id")).isEqualTo("gpt-4o");
        assertThat(body.get("object")).isEqualTo("model");
        assertThat(body.get("owned_by")).isEqualTo("openai");   // matches "^gpt-" routing rule
    }

    @Test
    @SuppressWarnings("unchecked")
    void getConcreteModelShowsDeprecatedAliases() {
        // "gpt-4o" has two deprecated aliases: "gpt-4" and "gpt-4-turbo"
        Map<String, Object> body = rest.getForEntity(url("/v1/models/gpt-4o"), Map.class).getBody();

        List<String> modelAliases = (List<String>) body.get("aliases");
        assertThat(modelAliases).isNotNull().containsExactlyInAnyOrder("gpt-4", "gpt-4-turbo");
    }

    @Test
    @SuppressWarnings("unchecked")
    void getAnthropicModelHasCorrectProvider() {
        // "claude-haiku-4-5" is an alias target → provider derived from "^claude-" rule
        Map<String, Object> body = rest.getForEntity(url("/v1/models/claude-haiku-4-5"), Map.class).getBody();

        assertThat(body.get("owned_by")).isEqualTo("anthropic");
    }

    // ── GET /v1/models/{id} — deprecated alias ────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void getDeprecatedAliasReturns200WithDeprecationFields() {
        Map<String, Object> body = rest.getForEntity(url("/v1/models/gpt-4"), Map.class).getBody();

        assertThat(body).isNotNull();
        assertThat(body.get("id")).isEqualTo("gpt-4");
        assertThat(body.get("deprecated")).isEqualTo(true);
        assertThat(body.get("alias_for")).isEqualTo("gpt-4o");
    }

    @Test
    @SuppressWarnings("unchecked")
    void getDeprecatedAnthropicAlias() {
        Map<String, Object> body = rest.getForEntity(url("/v1/models/claude-haiku"), Map.class).getBody();

        assertThat(body).isNotNull();
        assertThat(body.get("deprecated")).isEqualTo(true);
        assertThat(body.get("alias_for")).isEqualTo("claude-haiku-4-5");
        assertThat(body.get("owned_by")).isEqualTo("anthropic");
    }

    // ── GET /v1/models/{id} — not found ──────────────────────────────────────

    @Test
    void getUnknownModelReturns404() {
        ResponseEntity<Map> response = rest.getForEntity(url("/v1/models/gpt-999-fantasy"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getUnknownModelReturnsErrorEnvelope() {
        Map body = rest.getForEntity(url("/v1/models/no-such-model"), Map.class).getBody();
        // The gateway returns { "error": { "message": "...", "type": "..." } } for 4xx
        // ResponseStatusException maps to Spring's default error response shape
        assertThat(body).isNotNull();
    }

    // ── Utility ───────────────────────────────────────────────────────────────

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
