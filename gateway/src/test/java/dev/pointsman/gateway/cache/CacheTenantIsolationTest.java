package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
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
 * THE headline invariant #2: one org's cached answer is NEVER served to another org. This is
 * genuinely a CACHE test, so it opts into the cache explicitly ({@link WithSemanticCache}) —
 * the test profile defaults cache-off so everything else exercises the real request path.
 * (Extracted from ApiKeyAuthIntegrationTest in the cache-off slice.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.auth.require-virtual-key=true")
@ActiveProfiles("test")
@WithSemanticCache
class CacheTenantIsolationTest {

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

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;

    private String rawA;
    private String rawB;

    @BeforeEach
    void seed() {
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(ANSWER)));
        rawA = issueKey("Cache Org A " + System.nanoTime());
        rawB = issueKey("Cache Org B " + System.nanoTime());
    }

    private String issueKey(String orgName) {
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        return admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
    }

    private ResponseEntity<Map> chat(String rawKey, String prompt) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "stream", false);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void cacheIsIsolatedBetweenOrgs() {
        String prompt = "what is the capital city of France please " + System.nanoTime();

        // Org A: first call is a MISS → provider call #1, then cached for A.
        ResponseEntity<Map> a1 = chat(rawA, prompt);
        assertThat(a1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(a1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org B, same prompt: must NOT see A's cached answer → MISS → provider call #2.
        ResponseEntity<Map> b1 = chat(rawB, prompt);
        assertThat(b1.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Org A again: served from A's cache → HIT, no new provider call.
        ResponseEntity<Map> a2 = chat(rawA, prompt);
        assertThat(a2.getHeaders().getFirst("X-Cache")).startsWith("HIT");

        // Exactly two provider calls total proves B never hit A's cache.
        provider.verify(exactly(2), postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }
}
