package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.identity.ApiKeyRepository;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.IdentityAdminService.KeySpec;
import io.illg.gateway.identity.KeyStatus;
import io.illg.gateway.identity.Organization;
import io.illg.gateway.identity.OrganizationRepository;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of data-plane API-key auth on {@code /v1/**} with enforcement turned on
 * ({@code require-virtual-key=true}) and a REAL {@link io.illg.gateway.identity.IdentityResolver}
 * (H2-backed, no Redis): missing/invalid/revoked keys are rejected, a key issued through
 * {@link IdentityAdminService} is accepted, usage is recorded against its identity chain, the per-key
 * model allow-list is enforced, and — the headline invariant #2 — one org's cached answer is never
 * served to another org.
 *
 * <p>(Ported from the legacy {@code VirtualKeyAuthIntegrationTest} at the cutover. The legacy
 * "revocation is instant" test relied on the legacy authenticator's in-process evict; the new path's
 * instant revocation is the pub/sub invalidation proven in {@code IdentityFanOutTest} /
 * {@code IdentityResolverTest} — without Redis, staleness is bounded by the resolver's L1 TTL.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.auth.require-virtual-key=true")
@ActiveProfiles("test")
class ApiKeyAuthIntegrationTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    private static final String ANSWER = """
            {
              "id": "c", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
              "choices": [{"index": 0, "message": {"role": "assistant", "content": "ok"}, "finish_reason": "stop"}],
              "usage": {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}
            }
            """;

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    OrganizationRepository orgs;
    @Autowired
    ApiKeyRepository apiKeys;
    @Autowired
    UsageEventRepository usageEvents;
    @Autowired
    IdentityAdminService admin;

    private String rawA;
    private String rawB;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        apiKeys.deleteAll();
        orgs.deleteAll();
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(ANSWER)));

        rawA = issueKey("Org A", List.of());   // unrestricted (all models)
        rawB = issueKey("Org B", List.of());
    }

    /** Creates an org + a key under it with the given model allow-list; returns the raw key. */
    private String issueKey(String orgName, List<String> allowedModels) {
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        return admin.issueKey(new KeySpec(orgName, null, null, org.getId(),
                null, allowedModels, Map.of(), null)).rawKey();
    }

    private ResponseEntity<Map> chat(String rawKey, String model, String prompt) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (rawKey != null) {
            headers.setBearerAuth(rawKey);
        }
        Map<String, Object> body = Map.of("model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "stream", false);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void rejectsMissingKey() {
        assertThat(chat(null, "gpt-4o-mini", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rejectsInvalidKey() {
        assertThat(chat("sk-illg-0000000000000000000000000000dead", "gpt-4o-mini",
                "hello there how are you today").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void acceptsValidKey() {
        assertThat(chat(rawA, "gpt-4o-mini", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        provider.verify(postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void recordsUsageAgainstTheKeysIdentityChain() throws InterruptedException {
        assertThat(chat(rawA, "gpt-4o-mini", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // Usage recording is async — poll briefly for the event to land.
        UsageEvent recorded = null;
        for (int i = 0; i < 30 && recorded == null; i++) {
            recorded = usageEvents.findAll().stream().findFirst().orElse(null);
            if (recorded == null) {
                Thread.sleep(100);
            }
        }
        assertThat(recorded).as("a UsageEvent should be recorded").isNotNull();
        assertThat(recorded.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(recorded.getTotalTokens()).isEqualTo(6);
        assertThat(recorded.getApiKeyId()).isNotNull();          // attributed to the key…
        assertThat(recorded.getOrgId()).isNotNull();             // …and its org (the chain columns)
        assertThat(recorded.isCacheHit()).isFalse();
    }

    @Test
    void rejectsRevokedKey() {
        String raw = issueKey("Org R", List.of());
        // Revoke through the service BEFORE first use — never authenticated, so no cached bundle.
        io.illg.gateway.identity.ApiKey k = apiKeys.findAll().stream()
                .filter(key -> key.getStatus() == KeyStatus.ACTIVE && "Org R".equals(key.getLabel()))
                .findFirst().orElseThrow();
        admin.revokeKey(k.getId());

        assertThat(chat(raw, "gpt-4o-mini", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void enforcesPerKeyModelAllowList() {
        String restricted = issueKey("Org Scoped", List.of("gpt-4o-mini"));
        // allowed model → OK
        assertThat(chat(restricted, "gpt-4o-mini", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        // disallowed model → 403, before any provider routing
        assertThat(chat(restricted, "gpt-4o", "hello there how are you today")
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void cacheIsIsolatedBetweenOrgs() {
        String prompt = "what is the capital city of France please";

        // Org A: first call is a MISS → provider call #1, then cached for A.
        ResponseEntity<Map> a1 = chat(rawA, "gpt-4o-mini", prompt);
        assertThat(a1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org B, same prompt: must NOT see A's cached answer → MISS → provider call #2.
        ResponseEntity<Map> b1 = chat(rawB, "gpt-4o-mini", prompt);
        assertThat(b1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org A again: served from A's cache → HIT, no new provider call.
        ResponseEntity<Map> a2 = chat(rawA, "gpt-4o-mini", prompt);
        assertThat(a2.getHeaders().getFirst("X-Cache")).startsWith("HIT");

        // Exactly two provider calls total proves B never hit A's cache.
        provider.verify(exactly(2), postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }
}
