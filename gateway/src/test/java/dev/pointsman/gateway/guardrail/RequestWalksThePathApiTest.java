package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSetting;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingRepository;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings;
import dev.pointsman.gateway.core.scope.ScopeRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A request walks a path - the first behaviour-capable commit of the arc, pinned through the REAL
 * request path (real HTTP, real keys, the real controller pipeline), not through a rule in
 * isolation.
 *
 * <p>Three pins:
 * <ul>
 *   <li>An organisation-backed credential resolves the same guardrail decisions as before: its
 *       tenant row applies (a tightening ceiling actually fires), because the path's tenant node
 *       carries the scope derived from the organisation - the walk finds the row the string
 *       found.</li>
 *   <li>A credential with no organisation likewise: a root-only path finds no override and the
 *       global value stands, exactly what its failed string lookup always produced - and another
 *       tenant's row does not leak into it.</li>
 *   <li>The path on the guardrail context is THE SAME derivation the shadow counted -
 *       {@code ScopePathShadow.observe} returns what it measured and the controller passes that
 *       on, so asserting the context path equals the canonical derivation for the credential pins
 *       the value; the single-call construction is what makes it the same instance.</li>
 * </ul>
 *
 * <p>The mutation this suite must redden: the controller passing a ROOT-ONLY path regardless of
 * the credential - the shape of mistake that would silently apply global settings to every
 * tenant. The org pin catches it (the tenant ceiling would stop firing).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=path-walk")
@ActiveProfiles("test")
class RequestWalksThePathApiTest {

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    /** Captures the INPUT context the chain actually saw - path assertions read from here. */
    static final AtomicReference<GuardrailContext> lastInputContext = new AtomicReference<>();

    @TestConfiguration
    static class CaptureProbe {
        @Bean
        Guardrail pathCaptureProbe() {
            return new Guardrail() {
                @Override public String name() { return "path-capture-probe"; }
                @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
                @Override public GuardrailDecision inspect(GuardrailContext ctx) {
                    lastInputContext.set(ctx);
                    return GuardrailDecision.ALLOW;
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired GuardrailTenantSettingRepository tenantRepo;
    @Autowired GuardrailTenantSettings tenantSettings;

    @BeforeEach
    void reset() {
        lastInputContext.set(null);
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-path").done().install(providerRepo, modelRepo, modelRegistry);
    }

    private record OrgKey(UUID orgId, String rawKey) { }

    /** An organisation-backed credential, plus that org's tightening row for max-messages. */
    private OrgKey orgKeyWithMessageCeiling(int ceiling) {
        var org = admin.createOrganization("org-" + UUID.randomUUID(),
                IdentityAdminService.LimitSpec.NONE);
        var issued = admin.issueKey(new IdentityAdminService.KeySpec("path-key", null, null,
                org.getId(), IdentityAdminService.LimitSpec.NONE, List.of("m-path"), null, null, KeyKind.SERVICE, null));
        tenantRepo.saveAndFlush(new GuardrailTenantSetting(org.getId(), "max-messages", true,
                "enforce", Map.of("max", ceiling)));
        tenantSettings.reload();
        return new OrgKey(org.getId(), issued.rawKey());
    }

    @Test
    @DisplayName("an organisation-backed credential resolves as before: its tenant ceiling fires through the real request path")
    void orgCredentialResolvesItsTenantRowThroughThePath() {
        OrgKey ok = orgKeyWithMessageCeiling(1);

        ResponseEntity<String> over = chat(ok.rawKey(), "over", "the ceiling");
        assertThat(over.getStatusCode().value())
                .as("two messages against the org's ceiling of 1 - the row must apply; a root-only "
                        + "path would silently resolve global (200) and THAT is the mutation. body: %s",
                        over.getBody())
                .isEqualTo(400);
        assertThat(over.getBody()).contains("guardrail_violation");

        ResponseEntity<String> under = chat(ok.rawKey(), "just one");
        assertThat(under.getStatusCode().value()).as("body: %s", under.getBody()).isEqualTo(200);
    }

    @Test
    @DisplayName("a credential with no organisation resolves global - a root-only path finds nothing, and no other tenant's row leaks")
    void noOrgCredentialResolvesGlobalThroughARootOnlyPath() {
        orgKeyWithMessageCeiling(1);   // someone ELSE's tightening row, in the store
        String standalone = ScopeChainFixture.chain().key("m-path").issue(admin);

        ResponseEntity<String> res = chat(standalone, "two", "messages");
        assertThat(res.getStatusCode().value())
                .as("global max-messages (200) governs; the other org's ceiling of 1 must not leak. body: %s",
                        res.getBody())
                .isEqualTo(200);

        GuardrailContext seen = lastInputContext.get();
        assertThat(seen).isNotNull();
        assertThat(seen.scopePath())
                .as("no organisation -> the ROOT-ONLY derivation, not null: the walk runs and finds nothing")
                .isEqualTo(ScopePathShadow.derive(null, null).path());
        assertThat(seen.scopePath().fromTargetToRoot())
                .extracting(ScopeRef::kind)
                .containsExactly(ScopeRef.Kind.PLATFORM);
    }

    @Test
    @DisplayName("the path on the context IS the shadow's derivation for the credential, and the string rides alongside")
    void thePathIsTheShadowsDerivation() {
        OrgKey ok = orgKeyWithMessageCeiling(5);

        ResponseEntity<String> res = chat(ok.rawKey(), "hello");
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);

        GuardrailContext seen = lastInputContext.get();
        assertThat(seen).isNotNull();
        assertThat(seen.scopePath())
                .as("the canonical derivation for this credential - observe() returned it and the "
                        + "controller passed it on, one derivation for the count and the walk")
                .isEqualTo(ScopePathShadow.derive(null, ok.orgId()).path());
        assertThat(seen.tenantId())
                .as("the string is carried alongside the path, not replaced by it")
                .isEqualTo(ok.orgId().toString());
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String key, String... messages) {
        List<Map<String, String>> msgs = java.util.Arrays.stream(messages)
                .map(m -> Map.of("role", "user", "content", m)).toList();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(key);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "m-path", "messages", msgs), headers), String.class);
    }
}
