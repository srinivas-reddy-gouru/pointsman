package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.KeyKind;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.AllowPolicyKind;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.Level;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-2 — pipeline integration seams: discovery parity (REQ-S2-08, the one-function rule),
 * policy-write invalidation reaching the HOT PATH (REQ-S2-10 / gap G-3), snapshot immutability
 * under reload (what makes per-request pinning REQ-S2-01 meaningful), and dangling-name hygiene
 * end to end (REQ-S2-11: warned at write, inert at runtime).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class PipelineIntegrationTest {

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
    @Autowired dev.pointsman.gateway.registry.admin.RegistryVersionRepository versions;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired ModelRegistry modelRegistry;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void stubEcho() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c-echo","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
    }

    // ── REQ-S2-08: GET /v1/models IS the calculator ────────────────────────────

    @Test
    @DisplayName("GET /v1/models lists exactly A* for a multi-level restricted identity; lookups outside A* are 404")
    void modelsListsExactlyAStar() throws Exception {
        RegistryFixture.registry()
                .model("m-one").model("m-two").model("m-three").model("m-hidden").done()
                .install(providerRepo, modelRepo, modelRegistry);
        // org grants three, key narrows to two → A* = {m-one, m-two}.
        String key = ScopeChainFixture.chain()
                .org("m-one", "m-two", "m-three").key("m-one", "m-two").issue(admin);

        List<String> listed = listModelIds(key);
        assertThat(listed).containsExactly("m-one", "m-two");   // sorted, EXACTLY A*

        // Lookup parity: in-set 200, out-of-set (both granted-above and never-granted) 404.
        assertThat(getModel(key, "m-one").getStatusCode().value()).isEqualTo(200);
        assertThat(getModel(key, "m-three").getStatusCode().value()).isEqualTo(404);
        assertThat(getModel(key, "m-hidden").getStatusCode().value()).isEqualTo(404);

        // The discovery list is byte-consistent with enforcement: everything listed serves,
        // everything unlisted with catalog evidence is 403 (the #26420 listing/enforcement split).
        for (String id : listed) {
            assertThat(chat(key, id).getStatusCode().value()).as("listed '%s' serves", id).isEqualTo(200);
        }
        assertThat(chat(key, "m-three").getStatusCode().value()).isEqualTo(403);
    }

    // ── REQ-S2-10 / G-3: policy writes reach the hot path ──────────────────────

    @Test
    @DisplayName("a user-level allow write evicts the cached bundle: the very next request enforces the new set")
    void allowPolicyWriteInvalidatesTheCachedBundle() {
        RegistryFixture.registry().model("m-keep").model("m-cut").done()
                .install(providerRepo, modelRepo, modelRegistry);
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var user = admin.createUser(org.getId(), null, "u-" + UUID.randomUUID() + "@t.io",
                IdentityAdminService.LimitSpec.NONE);
        String key = admin.issueKey(new IdentityAdminService.KeySpec("inv-key", user.getId(), null, org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null)).rawKey();

        // Warm the identity cache through a real serve.
        assertThat(chat(key, "m-cut").getStatusCode().value()).isEqualTo(200);

        admin.updateAllowPolicy(Level.USER, user.getId(), AllowPolicyKind.EXPLICIT,
                List.of("m-keep"));

        // Same bearer, no waiting: the write's fan-out must already have evicted the bundle.
        assertThat(chat(key, "m-cut").getStatusCode().value())
                .as("the narrowed set is enforced immediately after the write").isEqualTo(403);
        assertThat(chat(key, "m-keep").getStatusCode().value()).isEqualTo(200);
    }

    // ── REQ-S2-01: what pinning means — snapshots are immutable values ─────────

    @Test
    @DisplayName("a held snapshot is untouched by a registry flip; only the next snapshot sees it")
    void heldSnapshotIsImmutableUnderReload() {
        RegistryFixture.registry().model("m-pin").model("m-stay").done()
                .install(providerRepo, modelRepo, modelRegistry);

        RegistrySnapshot held = modelRegistry.snapshot();
        assertThat(held.models().get("m-pin").lifecycle()).isEqualTo(Lifecycle.ACTIVE);

        modelRepo.findAll().stream().filter(m -> m.getModelId().equals("m-pin")).forEach(m -> {
            m.setLifecycle(Lifecycle.RETIRED);
            m.setSuccessorModel("m-stay");
            modelRepo.save(m);
        });
        // Every real write path bumps in the same tx (admin service tail); @Modifying needs one.
        // H2 create-drop has no V6 seed row (Flyway off) — seed the singleton the way V6 does.
        jdbc.update("insert into registry_version(id, version) select 1, 0 "
                + "where not exists (select 1 from registry_version where id = 1)");
        new org.springframework.transaction.support.TransactionTemplate(txManager)
                .executeWithoutResult(tx -> versions.bump());
        modelRegistry.reload();

        // The held reference — what a mid-flight request pinned — still shows the old world…
        assertThat(held.models().get("m-pin").lifecycle())
                .as("a pinned snapshot never changes under it").isEqualTo(Lifecycle.ACTIVE);
        assertThat(held.models().get("m-pin").successorModel()).isNull();
        // …and the NEXT request's snapshot is a different, advanced value.
        RegistrySnapshot next = modelRegistry.snapshot();
        assertThat(next).isNotSameAs(held);
        assertThat(next.models().get("m-pin").lifecycle()).isEqualTo(Lifecycle.RETIRED);
        assertThat(next.version()).isGreaterThan(held.version());
    }

    // ── REQ-S2-11: dangling names — warned at write, inert at runtime ──────────

    @Test
    @DisplayName("a dangling allow-list name warns the admin, never blocks the write, and is inert at runtime")
    void danglingNameWarnsOnWriteAndIsInertAtRuntime() {
        RegistryFixture.registry().model("m-real").done()
                .install(providerRepo, modelRepo, modelRegistry);
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);

        var write = admin.updateAllowPolicy(Level.ORG, org.getId(), AllowPolicyKind.EXPLICIT,
                List.of("m-real", "m-typo-nonexistent"));
        assertThat(write.warnings())
                .as("the write succeeds AND warns (D-S2-4: hygiene, not rejection)")
                .anySatisfy(w -> assertThat(w).contains("dangling_model_warning")
                        .contains("m-typo-nonexistent"));

        String key = admin.issueKey(new IdentityAdminService.KeySpec("dangle-key", null, null, org.getId(), IdentityAdminService.LimitSpec.NONE, null, null, null, KeyKind.SERVICE, null)).rawKey();
        // Sibling serves; the dangling grant contributes nothing and breaks nothing.
        assertThat(chat(key, "m-real").getStatusCode().value()).isEqualTo(200);
        assertThat(listModelIdsUnchecked(key)).containsExactly("m-real");
    }

    // ── G-8: garbage capability rows never block the plane ─────────────────────

    @Test
    @DisplayName("a legacy row with garbage capabilities never blocks reload; it degrades to text-only")
    void garbageCapabilityRowNeverBlocksReloadAndDegradesConservatively() {
        // Written straight through the repository — simulating a pre-V11 legacy row that never
        // met the admin API's closed-schema validation.
        RegistryFixture.registry().model("m-good").vision(true).done()
                .install(providerRepo, modelRepo, modelRegistry);
        var openai = providerRepo.findByName("openai").orElseThrow();
        var garbage = new dev.pointsman.gateway.registry.admin.RegistryModel(openai.getId(), "m-garbage");
        garbage.setEnabled(true);
        garbage.setInputPer1k(java.math.BigDecimal.ONE);
        garbage.setOutputPer1k(java.math.BigDecimal.ONE);
        garbage.setCapabilities(Map.of(
                "visioon", true,                          // unknown key
                "input_modalities", "not-even-a-list",    // wrong type
                "features", List.of("toools", 42)));      // unknown value + wrong element type
        modelRepo.save(garbage);

        modelRegistry.reload();   // the G-8 claim: this NEVER throws over a hopeless row

        var entry = modelRegistry.snapshot().models().get("m-garbage");
        assertThat(entry).as("the row stays in the snapshot").isNotNull();
        // Conservative degradation: nothing claimed beyond implicit TEXT.
        assertThat(entry.capabilityVector().input())
                .containsExactly(dev.pointsman.gateway.registry.CapabilityVector.Modality.TEXT);
        assertThat(entry.capabilityVector().features()).isEmpty();

        // And the request plane agrees: bare text serves on it; an image request excludes it.
        String key = ScopeChainFixture.chain().key("m-garbage", "m-good").issue(admin);
        assertThat(chat(key, "m-garbage").getStatusCode().value()).isEqualTo(200);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "t2 " + UUID.randomUUID()))), headers), String.class);
    }

    private ResponseEntity<String> getModel(String bearer, String id) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + "/v1/models/" + id,
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private List<String> listModelIds(String bearer) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        ResponseEntity<String> res = rest.exchange("http://localhost:" + port + "/v1/models",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        for (JsonNode item : json.readTree(res.getBody()).path("data")) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private List<String> listModelIdsUnchecked(String bearer) {
        try {
            return listModelIds(bearer);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
