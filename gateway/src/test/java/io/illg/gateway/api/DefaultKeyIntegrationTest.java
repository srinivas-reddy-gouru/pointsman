package io.illg.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.illg.gateway.tenancy.UsageEventRepository;
import io.illg.gateway.tenancy.VirtualKeyPrincipal;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the no-auth "default key" (anonymous-consumer) path: with {@code require-virtual-key=false}
 * (the test profile) a <b>keyless</b> request is accepted and its usage is recorded under the sentinel
 * default-key id — so per-model / instance budgets accumulate from live keyless traffic (the PMB-2 fix).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DefaultKeyIntegrationTest {

    @RegisterExtension
    static WireMockExtension provider = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", provider::baseUrl);
        registry.add("spring.ai.anthropic.base-url", provider::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    UsageEventRepository usageEvents;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        provider.resetAll();
        provider.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o-mini\","
                                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1,"
                                + "\"total_tokens\":6}}")));
    }

    @Test
    void keylessRequestIsAcceptedAndRecordedUnderTheDefaultKey() throws InterruptedException {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);     // no Authorization header
        Map<String, Object> body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "hello there how are you")),
                "stream", false);

        var response = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Usage recording is async — poll for the row attributed to the sentinel default key.
        boolean recorded = false;
        for (int i = 0; i < 30 && !recorded; i++) {
            recorded = usageEvents.findAll().stream()
                    .anyMatch(e -> VirtualKeyPrincipal.ANON_KEY_ID.equals(e.getVirtualKeyId()));
            if (!recorded) {
                Thread.sleep(100);
            }
        }
        assertThat(recorded).as("keyless usage recorded under the default key").isTrue();
    }
}
