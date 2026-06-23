package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.tenancy.Tenant;
import io.illg.gateway.tenancy.TenantRepository;
import io.illg.gateway.tenancy.UsageEvent;
import io.illg.gateway.tenancy.UsageEventRepository;
import io.illg.gateway.tenancy.VirtualKey;
import io.illg.gateway.tenancy.VirtualKeyFactory;
import io.illg.gateway.tenancy.VirtualKeyRepository;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of per-key limit enforcement on {@code /v1/**}: a key over its monthly budget is
 * rejected 402, and a key over its requests-per-minute limit is rejected 429 — both before any
 * provider call.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.auth.require-virtual-key=true")
@ActiveProfiles("test")
class KeyLimitIntegrationTest {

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
    TenantRepository tenants;
    @Autowired
    VirtualKeyRepository keys;
    @Autowired
    VirtualKeyFactory factory;
    @Autowired
    UsageEventRepository usageEvents;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        keys.deleteAll();
        tenants.deleteAll();
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(ANSWER)));
    }

    private ResponseEntity<Map> chat(String rawKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "hello there how are you today")),
                "stream", false);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);
    }

    @Test
    void rejectsRequestOverMonthlyBudgetWith402() {
        Tenant tenant = tenants.save(new Tenant("Budgeted"));
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        VirtualKey key = new VirtualKey(tenant.getId(), g.keyHash(), g.keyPrefix(), "budgeted");
        key.setBudgetUsd(new BigDecimal("0.01"));
        keys.save(key);
        // Pre-existing spend already exceeds the $0.01 budget.
        usageEvents.save(new UsageEvent(tenant.getId(), key.getId(), "gpt-4o-mini", "openai",
                1000, 1000, 2000, new BigDecimal("0.02"), false));

        assertThat(chat(g.rawKey()).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        // Blocked before routing — provider never called.
        provider.verify(0, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void rejectsRequestOverTenantBudgetWith402() {
        // The tenant has a $0.01 cap; the key itself has no budget.
        Tenant tenant = tenants.save(new Tenant("CappedTenant", new BigDecimal("0.01")));
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        VirtualKey key = new VirtualKey(tenant.getId(), g.keyHash(), g.keyPrefix(), "no-key-budget");
        keys.save(key);
        // Pre-existing tenant-wide spend already exceeds the tenant budget.
        usageEvents.save(new UsageEvent(tenant.getId(), key.getId(), "gpt-4o-mini", "openai",
                1000, 1000, 2000, new BigDecimal("0.02"), false));

        assertThat(chat(g.rawKey()).getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        provider.verify(0, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    @Test
    void rejectsRequestOverRpmLimitWith429() {
        Tenant tenant = tenants.save(new Tenant("Throttled"));
        VirtualKeyFactory.GeneratedKey g = factory.newKey();
        VirtualKey key = new VirtualKey(tenant.getId(), g.keyHash(), g.keyPrefix(), "throttled");
        key.setRateLimitRpm(1);
        keys.save(key);

        assertThat(chat(g.rawKey()).getStatusCode()).isEqualTo(HttpStatus.OK);            // 1st within limit
        assertThat(chat(g.rawKey()).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS); // 2nd exceeds
    }
}
