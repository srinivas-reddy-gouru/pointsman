package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.guardrail.GuardrailEventRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import io.micrometer.core.instrument.MeterRegistry;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * UX-3 — {@code POST /admin/guardrails/dry-run}. The load-bearing pin is
 * <b>M-NO-SIDE-EFFECTS</b>: a dry-run through the REAL Spring context writes zero new
 * {@code guardrail_events} rows and moves zero production guardrail counters — the "leaves no
 * trace" guarantee proven against the real sinks, not a mock's absence. Mutation: wire the
 * production auditor into the walk → red.
 *
 * <p>Plus the composed-walk pins: an upstream enforce-redact flows forward (downstream
 * {@code saw: transformed}, pinned via the actual text); an enforce-block halts — downstream
 * input stations AND the whole output stage read {@code not reached}; a disabled rule
 * shadow-evaluates at its position (state {@code off} is the disambiguator); externals are
 * never invoked (the unroutable-URL proof: a real invocation would fail loudly, the row just
 * says {@code external — not evaluated}); both-stage rules produce one row per stage always;
 * and EVERY verdict in the response vocabulary is a "would" (or one of the three non-verdicts).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=guardrail-dry-run",
        "pointsman.guardrails.rules.pii.enabled=true",
        "pointsman.guardrails.rules.pii.mode=enforce",
        "pointsman.guardrails.rules.pii.action=redact",
        "pointsman.guardrails.rules.blocked-pattern.enabled=true",
        "pointsman.guardrails.rules.blocked-pattern.mode=enforce",
        "pointsman.guardrails.rules.blocked-pattern.patterns[0]=codeword-x",
        "pointsman.guardrails.rules.secrets.enabled=false",
        "pointsman.guardrails.rules.openai-moderation.enabled=true",
        "pointsman.guardrails.rules.openai-moderation.mode=enforce",
        "pointsman.guardrails.rules.openai-moderation.url=http://localhost:1/never",
})
@ActiveProfiles("test")
class GuardrailDryRunApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired GuardrailEventRepository events;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));
    }

    // ── M-NO-SIDE-EFFECTS: the slice's load-bearing artifact ─────────────────────────

    @Test
    @DisplayName("M-NO-SIDE-EFFECTS: a dry-run that redacts, shadow-blocks, and halts writes NO rows and moves NO counters")
    void leavesNoTrace() throws InterruptedException {
        long rowsBefore = events.count();
        double countersBefore = guardrailCounterSum();

        // fires pii (redact), secrets' shadow, and blocked-pattern's halt — the loud path
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user",
                        "content", "codeword-x mail a@b.com key AKIAIOSFODNN7EXAMPLE"))));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);

        Thread.sleep(300);   // the async recorder's window — absence must survive it
        assertThat(events.count()).as("zero guardrail_events rows — the audit trail is untouched")
                .isEqualTo(rowsBefore);
        assertThat(guardrailCounterSum()).as("zero movement on the production counters")
                .isEqualTo(countersBefore);
    }

    private double guardrailCounterSum() {
        return meters.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("gateway.guardrail."))
                .flatMap(m -> java.util.stream.StreamSupport.stream(m.measure().spliterator(), false))
                .mapToDouble(io.micrometer.core.instrument.Measurement::getValue).sum();
    }

    // ── the composed walk ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("compose: enforce-redact flows forward — downstream saw:transformed, pinned via the actual text")
    void redactFlowsForward() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user", "content", "mail a@b.com please"))));
        List<Map<String, Object>> rows = rows(res);

        Map<String, Object> pii = row(rows, "pii", "input");
        assertThat(pii.get("verdict")).isEqualTo("would redact: 1");
        assertThat(pii.get("saw")).isEqualTo("original");
        assertThat(pii.get("effective_state")).isEqualTo("enforce");

        // secrets sits after pii (order 300 > 250): it saw the REDACTED text
        Map<String, Object> secrets = row(rows, "secrets", "input");
        assertThat(secrets.get("saw")).isEqualTo("transformed");
        assertThat(secrets.get("effective_state")).as("disabled rules shadow-evaluate").isEqualTo("off");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> transforms = (List<Map<String, Object>>) res.getBody().get("transforms");
        assertThat(transforms).hasSize(1);
        assertThat(transforms.get(0).get("after")).isEqualTo("pii");
        assertThat((String) transforms.get(0).get("text"))
                .contains("[REDACTED_EMAIL]").doesNotContain("a@b.com");
    }

    @Test
    @DisplayName("halt: an enforce-block stops the stage AND the output stage — downstream reads not reached")
    void enforceBlockHalts() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user", "content", "codeword-x hello")),
                        "response_text", "an answer"));
        List<Map<String, Object>> rows = rows(res);

        assertThat(row(rows, "blocked-pattern", "input").get("verdict")).isEqualTo("would block");
        assertThat(row(rows, "pii", "input").get("verdict"))
                .as("downstream input station").isEqualTo("not reached");
        assertThat(row(rows, "response-blocked-pattern", "output").get("verdict"))
                .as("an input block means the model is never called — the output stage doesn't run")
                .isEqualTo("not reached");
    }

    @Test
    @DisplayName("shadow: a disabled rule that would fire keeps its decision's nature at state off")
    void disabledShadowKeepsTheDecision() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user",
                        "content", "key AKIAIOSFODNN7EXAMPLE here"))));
        Map<String, Object> secrets = row(rows(res), "secrets", "input");
        assertThat(secrets.get("effective_state")).isEqualTo("off");
        assertThat(secrets.get("verdict")).as("the shadow reports what WOULD happen if enabled")
                .isEqualTo("would block");
    }

    @Test
    @DisplayName("externals are never invoked: unroutable URL, still 200 — the row says so; both-stage rules row per stage")
    void externalsNotEvaluatedAndBothStage() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user", "content", "hello")),
                        "response_text", "an answer"));
        assertThat(res.getStatusCode()).as("a real invocation of localhost:1 would fail loudly")
                .isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = rows(res);
        assertThat(row(rows, "openai-moderation", "input").get("verdict")).isEqualTo("external - not evaluated");
        assertThat(row(rows, "openai-moderation", "output").get("verdict")).isEqualTo("external - not evaluated");
    }

    @Test
    @DisplayName("every verdict in the vocabulary is a 'would' (or one of the three non-verdicts); no response text → the output stations say so")
    void verdictVocabularyIsWouldTense() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user", "content", "hello"))));
        List<Map<String, Object>> rows = rows(res);
        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(r -> assertThat((String) r.get("verdict"))
                .matches("^(would .+|not reached|external - not evaluated|no response provided)$"));
        assertThat(row(rows, "response-blocked-pattern", "output").get("verdict"))
                .isEqualTo("no response provided");
    }

    @Test
    @DisplayName("Phase 3: a transform carries spans - slicing the text with them yields exactly the changed region")
    void transformCarriesSpans() {
        ResponseEntity<Map<String, Object>> res = dryRun("admin",
                Map.of("messages", List.of(Map.of("role", "user", "content", "mail a@b.com please"))));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> transforms = (List<Map<String, Object>>) res.getBody().get("transforms");
        assertThat(transforms).hasSize(1);
        String text = (String) transforms.get(0).get("text");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> spans = (List<Map<String, Object>>) transforms.get(0).get("spans");
        assertThat(spans).as("the diff-derived changed regions ride the wire").hasSize(1);
        int start = (Integer) spans.get(0).get("start");
        int end = (Integer) spans.get(0).get("end");
        assertThat(text.substring(start, end)).contains("REDACTED_EMAIL");
    }

    // ── the gate + the contract ──────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN reject-gated; malformed body → 400")
    void gateAndValidation() {
        assertThat(dryRun("viewer", Map.of("messages",
                List.of(Map.of("role", "user", "content", "x")))).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(dryRun("admin", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dryRun("admin", Map.of("messages", List.of())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private ResponseEntity<Map<String, Object>> dryRun(String user, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth(user, "pw").exchange(
                "http://localhost:" + port + "/admin/guardrails/dry-run",
                org.springframework.http.HttpMethod.POST, new HttpEntity<>(body, headers),
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) r.getBody().get("rows");
    }

    private static Map<String, Object> row(List<Map<String, Object>> rows, String name, String stage) {
        return rows.stream().filter(r -> name.equals(r.get("name")) && stage.equals(r.get("stage")))
                .findFirst().orElseThrow(() -> new AssertionError("no row " + name + "/" + stage));
    }
}
