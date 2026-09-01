package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /admin/cache/probe} through the real Spring context: ADMIN reject-gated,
 * validated, and answering with the live pipeline's own machinery (test profile: hashing
 * embedder, lexical verification by default). The cache is OFF in this profile and the probe
 * still answers — {@code cache_enabled: false} rides the response instead of the tool going
 * dark, because threshold tuning happens before enabling.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CacheProbeApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));
    }

    @Test
    @DisplayName("identical texts: identical:true, cosine 1.0, clears the threshold, verifier accepts, would hit")
    void identicalPair() {
        String text = "what is the refund policy for annual subscriptions";
        Map<String, Object> res = probe("admin", text, text).getBody();

        assertThat(res.get("identical")).isEqualTo(true);
        assertThat(res.get("cache_enabled"))
                .as("test profile keeps the cache off; the probe answers anyway and says so")
                .isEqualTo(false);
        assertThat((String) res.get("verification")).isEqualTo("lexical");
        assertThat((String) res.get("embedder")).contains("hashing");

        Map<String, Object> semantic = semantic(res);
        assertThat(semantic.get("outcome")).isEqualTo("consulted");
        assertThat((Double) semantic.get("similarity")).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(semantic.get("clears_threshold")).isEqualTo(true);
        assertThat(semantic.get("verifier_accepts")).isEqualTo(true);
        assertThat(semantic.get("would_hit")).isEqualTo(true);
    }

    @Test
    @DisplayName("unrelated texts: below the threshold, would miss — with the numbers, not just a verdict")
    void unrelatedPair() {
        Map<String, Object> res = probe("admin",
                "the quick brown fox jumps over the lazy dog repeatedly",
                "quarterly revenue projections for the upcoming fiscal year").getBody();

        Map<String, Object> semantic = semantic(res);
        assertThat(semantic.get("outcome")).isEqualTo("consulted");
        assertThat((Double) semantic.get("similarity")).isLessThan((Double) res.get("threshold"));
        assertThat(semantic.get("clears_threshold")).isEqualTo(false);
        assertThat(semantic.get("would_hit")).isEqualTo(false);
    }

    @Test
    @DisplayName("a short text fires the min-length gate, named for the text that fired it, numbers null")
    void shortTextGates() {
        Map<String, Object> res = probe("admin",
                "what is the refund policy for annual subscriptions", "hi").getBody();

        Map<String, Object> semantic = semantic(res);
        assertThat(semantic.get("outcome")).isEqualTo("skipped-short");
        assertThat(semantic.get("gated_text")).isEqualTo("b");
        assertThat(semantic.get("similarity")).isNull();
        assertThat(semantic.get("would_hit")).isNull();
        assertThat((Double) res.get("threshold")).as("the threshold is always reported").isPositive();
    }

    @Test
    @DisplayName("ADMIN reject-gated; missing text → 400")
    void gateAndValidation() {
        assertThat(probe("viewer", "long enough text for the minimum gate aaaa",
                "long enough text for the minimum gate bbbb").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(raw("admin", Map.of("text_a", "only one text")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(raw("admin", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private ResponseEntity<Map<String, Object>> probe(String user, String a, String b) {
        return raw(user, Map.of("text_a", a, "text_b", b));
    }

    private ResponseEntity<Map<String, Object>> raw(String user, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth(user, "pw").exchange(
                "http://localhost:" + port + "/admin/cache/probe",
                HttpMethod.POST, new HttpEntity<>(body, headers),
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> semantic(Map<String, Object> res) {
        return (Map<String, Object>) res.get("semantic");
    }
}
