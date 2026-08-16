package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-9 — the transparency contract (REQ-S10-01..05): RFC 9745/8594 deprecation signaling with
 * REGISTRY-SOURCED values (absent fields omitted, never guessed), ACTIVE serves carry none, the
 * unified error-body schema across the four flavors, X-Served-Provider on serves, the directive
 * 400s, and the {@code service_tier} passthrough gate (REQ-S9-08). The X-Routing-Mode /
 * X-Route-Mode independence pin (V-14 hazard) lives here too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TransparencyContractTest {

    private static final String ECHO = """
            {"id":"c","object":"chat.completion",
             "model":"{{jsonPath request.body '$.model'}}",
             "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired CooldownCache cooldownCache;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    // ── REQ-S10-03: RFC deprecation signaling ──────────────────────────────────

    @Test
    @DisplayName("a DEPRECATED-served response carries Deprecation @unix-ts + Sunset http-date + successor Link")
    void deprecatedServeCarriesTheRfcHeaders() {
        Instant deprecatedAt = Instant.parse("2026-06-01T00:00:00Z");
        RegistryFixture.registry()
                .model("m-dep").lifecycle(Lifecycle.DEPRECATED).deprecatedAt(deprecatedAt)
                        .successor("m-next").family("f")
                .model("m-next").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dep", "m-next").issue(admin);

        ResponseEntity<String> res = chat(key, "m-dep", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Deprecation"))
                .as("RFC 9745: @unix-ts from the registry's deprecated_at")
                .isEqualTo("@" + deprecatedAt.getEpochSecond());
        assertThat(res.getHeaders().getFirst("Sunset"))
                .as("RFC 8594: IMF-fixdate of retirement_date (fixture default 2026-12-31)")
                .contains("Dec 2026").endsWith("GMT");
        assertThat(res.getHeaders().getFirst("Link"))
                .isEqualTo("</v1/models/m-next>; rel=\"successor-version\"");
    }

    @Test
    @DisplayName("an ACTIVE-served response carries NONE of the deprecation headers")
    void activeServeCarriesNoDeprecationHeaders() {
        RegistryFixture.registry().model("m-live").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-live").issue(admin);

        ResponseEntity<String> res = chat(key, "m-live", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Deprecation")).isNull();
        assertThat(res.getHeaders().getFirst("Sunset")).isNull();
        assertThat(res.getHeaders().getFirst("Link")).isNull();
        // …and the serve headers that ARE always present:
        assertThat(res.getHeaders().getFirst("X-Served-Provider")).isEqualTo("openai");
    }

    // ── REQ-S10-04: one error-body schema, four flavors ────────────────────────

    @Test
    @DisplayName("the unified error schema holds across 403 / 400-capability / 400-preference / 503")
    void unifiedErrorSchemaAcrossTheFourFlavors() throws Exception {
        RegistryFixture.registry()
                .model("m-mine")
                .model("m-theirs").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-mine").issue(admin);

        // 403 model_not_allowed (+ details.allowed_models)
        JsonNode denied = errorOf(chat(key, "m-theirs", Map.of()), 403);
        assertThat(denied.path("code").asText()).isEqualTo("model_not_allowed");
        assertThat(denied.path("details").path("allowed_models").isArray()).isTrue();

        // 400 no_capable_model_allowed (+ details.missing_capability)
        ResponseEntity<String> capRes = chatWithImage(key, "m-mine");
        JsonNode incapable = errorOf(capRes, 400);
        assertThat(incapable.path("code").asText()).isEqualTo("no_capable_model_allowed");
        assertThat(incapable.path("details").path("missing_capability").asText()).contains("image");
        assertThat(capRes.getHeaders().getFirst("X-Missing-Capability")).contains("image");

        // 400 invalid_route_preference (closed enum fails loudly)
        JsonNode badPref = errorOf(chat(key, "m-mine", Map.of("X-Route-Preference", "fastet")), 400);
        assertThat(badPref.path("code").asText()).isEqualTo("invalid_route_preference");

        // 400 invalid_route_mode
        JsonNode badMode = errorOf(chat(key, "m-mine", Map.of("X-Route-Mode", "always")), 400);
        assertThat(badMode.path("code").asText()).isEqualTo("invalid_route_mode");

        // 503 all_allowed_models_unavailable (+ details.attempted_models) — kill every wire.
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));
        JsonNode exhausted = errorOf(chat(key, "m-mine", Map.of()), 503);
        assertThat(exhausted.path("code").asText()).isEqualTo("all_allowed_models_unavailable");
        assertThat(exhausted.path("details").path("attempted_models").isArray()).isTrue();
        // The four legacy fields survive byte-compatible in every flavor.
        for (JsonNode e : List.of(denied, incapable, badPref, badMode, exhausted)) {
            assertThat(e.has("message") && e.has("type") && e.has("param") && e.has("code"))
                    .as("four-field envelope intact: %s", e).isTrue();
        }
    }

    // ── REQ-S9-08: service_tier gate ───────────────────────────────────────────

    @Test
    @DisplayName("service_tier forwards ONLY to a service_tiers-capable model; stripped otherwise; routing identical")
    void serviceTierGate() {
        RegistryFixture.registry()
                .model("m-tiered").serviceTiers(true)
                .model("m-plain").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-tiered", "m-plain").issue(admin);

        assertThat(chatBody(key, Map.of("model", "m-tiered", "service_tier", "flex"))
                .getStatusCode().value()).isEqualTo(200);
        providerMock.verify(1, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.service_tier", equalTo("flex"))));

        assertThat(chatBody(key, Map.of("model", "m-plain", "service_tier", "flex"))
                .getStatusCode().value()).as("identical routing for the non-supporting model")
                .isEqualTo(200);
        // The plain model's wire body carried NO service_tier (stripped, REQ-S9-08).
        providerMock.verify(0, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-plain")))
                .withRequestBody(matchingJsonPath("$.service_tier")));
    }

    // ── V-14 hazard: X-Routing-Mode ≠ X-Route-Mode ─────────────────────────────

    @Test
    @DisplayName("X-Routing-Mode (smart override) and X-Route-Mode (ladder mode) are read independently")
    void routingModeAndRouteModeNeverCollide() {
        RegistryFixture.registry().model("m-live").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-live").issue(admin);

        // Both headers together: neither 400s, the ladder mode echoes, the request serves.
        ResponseEntity<String> res = chat(key, "m-live", Map.of(
                "X-Routing-Mode", "quality",          // pre-existing smart-routing override
                "X-Route-Mode", "consistency"));      // slice-② ladder mode

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Route-Mode")).isEqualTo("consistency");
        // And the value of ONE must never leak into the OTHER's parser: a value valid only for
        // X-Routing-Mode, sent as X-Route-Mode, is a 400 (proves separate parsers).
        assertThat(chat(key, "m-live", Map.of("X-Route-Mode", "quality"))
                .getStatusCode().value()).isEqualTo(400);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private JsonNode errorOf(ResponseEntity<String> res, int expectedStatus) throws Exception {
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(expectedStatus);
        return json.readTree(res.getBody()).path("error");
    }

    private ResponseEntity<String> chat(String bearer, String model, Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        extraHeaders.forEach(headers::set);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "t9 " + UUID.randomUUID()))), headers), String.class);
    }

    private ResponseEntity<String> chatBody(String bearer, Map<String, Object> bodyExtras) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        Map<String, Object> body = new java.util.LinkedHashMap<>(bodyExtras);
        body.put("messages", List.of(Map.of("role", "user", "content", "tiered " + UUID.randomUUID())));
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> chatWithImage(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", List.of(
                                Map.of("type", "text", "text", "look"),
                                Map.of("type", "image_url", "image_url", Map.of("url", "https://x/i.png")))))),
                        headers), String.class);
    }
}
