package io.illg.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.identity.EffectiveAllowSet;
import io.illg.gateway.identity.EffectiveAllowSetCalculator;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.ratelimit.AdmissionTestFactory;
import io.illg.gateway.ratelimit.RateLimitGateway;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.registry.RegistrySnapshot;
import io.illg.gateway.registry.admin.RegistryModelRepository;
import io.illg.gateway.registry.admin.RegistryProviderRepository;
import io.illg.gateway.routing.PipelineFixtures.RegistryFixture;
import io.illg.gateway.routing.ResolutionOutcome.RouteSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T-3 — the resolution seam's two remaining specifics: determinism of the resolver as a FUNCTION
 * (REQ-S3-07: same inputs ⇒ byte-identical outcome; REQ-S3-09: RouteSet ordering is stable —
 * strategy randomness lives in stage 7, never stage 3), and admission binding to the RESOLVED id
 * (REQ-S3-11: an alias or typo cannot escape its target's model_limits). The admission-binding
 * test also exercises REQ-S3-10 (the ResolutionOutcome is the only export: admission reads the
 * resolved id, never {@code request.model()}'s raw string).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "illg.routing.groups.grp-det.strategy=priority",
        "illg.routing.groups.grp-det.candidates[0].provider=openai",
        "illg.routing.groups.grp-det.candidates[0].model=m-tier-a",
        "illg.routing.groups.grp-det.candidates[0].weight=2",
        "illg.routing.groups.grp-det.candidates[1].provider=openai",
        "illg.routing.groups.grp-det.candidates[1].model=m-tier-b",
        "illg.routing.groups.grp-det.candidates[1].weight=1",
})
@ActiveProfiles("test")
class ResolutionSeamTest {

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
    @Autowired ModelResolver resolver;
    @Autowired EffectiveAllowSetCalculator calculator;
    @Autowired ModelRegistry modelRegistry;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired io.illg.gateway.identity.IdentityAdminService admin;

    @MockBean RateLimitGateway rateLimitGateway;

    @BeforeEach
    void fixture() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c1","object":"chat.completion",
                         "model":"{{jsonPath request.body '$.model'}}",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry()
                .model("m-canon").alias("m-nick").price("3", "3")
                .model("m-tier-a").price("2", "2")
                .model("m-tier-b").price("1", "1").done()
                .install(providerRepo, modelRepo, modelRegistry);
    }

    // ── REQ-S3-07 + REQ-S3-09: the resolver is a deterministic function ────────

    @Test
    @DisplayName("50 identical invocations per rung produce ONE distinct outcome; RouteSet order is stable")
    void resolutionIsDeterministicIncludingRouteSetOrdering() {
        RegistrySnapshot snapshot = modelRegistry.snapshot();
        EffectiveAllowSet allowSet = calculator.compute(
                IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE), snapshot);
        ResolutionPolicy policy = new ResolutionPolicy(
                ResolutionPolicy.UnknownModel.FALLBACK_TO_ALLOWED,
                ResolutionPolicy.OnDenied.REJECT, null);
        Requirements requirements = Requirements.none();

        // One raw input per ladder rung this fixture can exercise (exact / alias / prefix /
        // tier / blank / garbage-fallback) — REQ-S3-03's first-hit-wins ladder, asserted here as
        // a deterministic FUNCTION (the same rung resolves identically across 50 calls).
        for (String raw : new String[] {"m-canon", "m-nick", "m-canon-4-5", "grp-det", "", "zzz-noise"}) {
            Set<ResolutionOutcome> distinct = new HashSet<>();
            for (int i = 0; i < 50; i++) {
                distinct.add(resolver.resolve(new ModelResolver.RawModel(raw, null, null),
                        requirements, allowSet, snapshot, policy));
            }
            assertThat(distinct).as("raw '%s' resolves identically every time", raw).hasSize(1);
            ResolutionOutcome outcome = distinct.iterator().next();
            if (outcome instanceof RouteSet routeSet) {
                // Record equality already pinned the ORDER (List.equals is positional) — spell
                // the REQ-S3-09 claim out once for the tier rung.
                assertThat(routeSet.eligible())
                        .as("RouteSet '%s' ordering is deterministic", raw)
                        .doesNotHaveDuplicates();
            }
        }
    }

    // ── REQ-S3-11: admission binds to the RESOLVED id ──────────────────────────

    @Test
    @DisplayName("model_limits admission sees the resolved id — alias and typo cannot dodge their target's limit")
    void admissionBindsToTheResolvedId() {
        when(rateLimitGateway.admit(any(), anyString(), anyString(), anyLong(), any(), any()))
                .thenReturn(AdmissionTestFactory.allowedUnlimited());
        String key = PipelineFixtures.ScopeChainFixture.chain().key("m-canon").issue(admin);

        assertThat(chat(key, "m-nick").getStatusCode().value()).isEqualTo(200);
        assertThat(chat(key, "m-canon-4-5").getStatusCode().value()).isEqualTo(200);

        ArgumentCaptor<String> modelArg = ArgumentCaptor.forClass(String.class);
        verify(rateLimitGateway, atLeastOnce())
                .admit(any(), modelArg.capture(), anyString(), anyLong(), any(), any());
        assertThat(modelArg.getAllValues())
                .as("every admission decision used the RESOLVED id, never the raw string")
                .containsOnly("m-canon");
    }

    private ResponseEntity<String> chat(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "seam " + UUID.randomUUID()))), headers), String.class);
    }
}
