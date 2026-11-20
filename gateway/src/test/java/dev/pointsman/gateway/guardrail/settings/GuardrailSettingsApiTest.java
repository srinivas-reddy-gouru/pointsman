package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.GuardrailService;
import dev.pointsman.gateway.guardrail.GuardrailViolationException;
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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P5b — guardrail rules become DB-editable, live, with no restart. The named pins:
 * <ul>
 *   <li><b>M-STALE-READ</b> (the phase's whole promise): a committed settings write bites the
 *       VERY NEXT request's evaluation. Mutation: cache mode/enabled at chain build (or once per
 *       request boundary) instead of reading per-eval → the after-write request still sees the old
 *       value → red.</li>
 *   <li><b>M-BOOT-FALLBACK</b>: an absent row falls back to the boot *Properties default (a fresh
 *       install behaves exactly as today). Mutation: absent row reads null/disabled → red.</li>
 *   <li><b>M-SETTINGS-VALIDATE</b>: invalid mode / unknown rule / bad PII type rejected at write.</li>
 *   <li><b>M-ATOMIC-PUBLISH</b>: a rolled-back write swaps no snapshot (the registry tail —
 *       reload only after commit). Mutation: publish before commit → the rollback still shows in
 *       the live snapshot → red.</li>
 * </ul>
 * H2 (PostgreSQL mode) here; the JSONB {@code params} write + snapshot swap also get a live-PG pass.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=guardrail-settings")
@ActiveProfiles("test")
class GuardrailSettingsApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired GuardrailSettingRepository repo;
    @Autowired GuardrailSettings snapshot;
    @Autowired GuardrailSettingsService service;
    @Autowired GuardrailService guardrails;
    @Autowired PlatformTransactionManager txm;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        repo.deleteAll();
        snapshot.reload();   // back to empty = pure boot
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        users.save(new AdminAccount("viewer", passwordEncoder.encode("pw"), Role.VIEWER));
    }

    /** A prompt carrying an email — pii (disabled by default) is the rule under test. */
    private ChatCompletionRequest emailPrompt() {
        return new ChatCompletionRequest("mock-chat",
                List.of(new ChatMessage("user", "please email me at alice@example.com")), null, null, null);
    }

    // ── M-BOOT-FALLBACK + M-STALE-READ, end to end through the REAL chain ───────

    @Test
    @DisplayName("M-BOOT-FALLBACK then M-STALE-READ: pii is off by default, and a DB write makes the NEXT request enforce it")
    void writeBitesTheNextRequest() {
        // boot: pii disabled → an email prompt sails through the input chain
        assertThatCode(() -> guardrails.applyInput(emailPrompt(), "_anon"))
                .as("M-BOOT-FALLBACK: absent row = boot default (pii off)").doesNotThrowAnyException();
        // the fallback passes the boot default BOTH ways — a boot-enabled rule stays on with no row
        assertThat(snapshot.enabledFor("max-messages", true)).as("boot-enabled passes through").isTrue();
        assertThat(snapshot.enabledFor("pii", false)).as("boot-disabled passes through").isFalse();

        // enable pii as an enforcing blocker via the DB write path (real commit → after-commit reload)
        put("pii", true, "enforce", Map.of("action", "block", "types", List.of("email")), HttpStatus.NO_CONTENT);

        // M-STALE-READ: the very next evaluation sees the new truth — no restart, no rebuild
        assertThatThrownBy(() -> guardrails.applyInput(emailPrompt(), "_anon"))
                .as("M-STALE-READ: the committed write bites the next request")
                .isInstanceOf(GuardrailViolationException.class);

        // and turning it back off is equally live
        put("pii", false, "monitor", Map.of(), HttpStatus.NO_CONTENT);
        assertThatCode(() -> guardrails.applyInput(emailPrompt(), "_anon"))
                .as("disabling is live too").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a numeric cap is live: lowering max-messages to 0 blocks the next request")
    void numericCapIsLive() {
        assertThatCode(() -> guardrails.applyInput(emailPrompt(), "_anon")).doesNotThrowAnyException();
        put("max-messages", true, "enforce", Map.of("max", 0), HttpStatus.NO_CONTENT);
        assertThatThrownBy(() -> guardrails.applyInput(emailPrompt(), "_anon"))
                .isInstanceOf(GuardrailViolationException.class);
    }

    // ── M-SETTINGS-VALIDATE ─────────────────────────────────────────────────────

    @Test
    @DisplayName("M-SETTINGS-VALIDATE: unknown rule, bad mode, bad PII type, and regex-write are all rejected")
    void writesAreValidated() {
        put("no-such-rule", true, "enforce", Map.of(), HttpStatus.BAD_REQUEST);
        put("pii", true, "banana", Map.of(), HttpStatus.BAD_REQUEST);
        put("pii", true, "enforce", Map.of("types", List.of("PASSPORT")), HttpStatus.BAD_REQUEST);
        put("max-messages", true, "enforce", Map.of("max", "lots"), HttpStatus.BAD_REQUEST);
        // regex patterns are gateway-config in v1 — writing them is refused (enabled/mode are fine)
        put("blocked-pattern", true, "enforce", Map.of("patterns", List.of(".*")), HttpStatus.BAD_REQUEST);
        put("blocked-pattern", false, "monitor", Map.of(), HttpStatus.NO_CONTENT);
        assertThat(repo.findById("no-such-rule")).isEmpty();
    }

    // ── M-ATOMIC-PUBLISH ────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-ATOMIC-PUBLISH: a rolled-back write swaps no snapshot (reload only after commit)")
    void rollbackSwapsNothing() {
        new TransactionTemplate(txm).execute(status -> {
            service.update("pii", new GuardrailSettingsService.SettingWrite(
                    true, "enforce", Map.of("action", "block"), null));
            status.setRollbackOnly();   // the write never commits
            return null;
        });
        // the DB row is gone AND the live snapshot never saw it — the next request is still boot
        assertThat(repo.findById("pii")).as("row rolled back").isEmpty();
        assertThat(snapshot.enabledFor("pii", false))
                .as("M-ATOMIC-PUBLISH: no commit → no snapshot swap").isFalse();
        assertThatCode(() -> guardrails.applyInput(emailPrompt(), "_anon")).doesNotThrowAnyException();
    }

    // ── gate ────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN-only: a VIEWER cannot write guardrail settings")
    void adminOnly() {
        var res = rest.withBasicAuth("viewer", "pw").exchange(
                url("/admin/control/guardrails/pii"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "enforce", "params", Map.of())), Void.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /**
     * v1 qualification gate 6 (Q06.10, 25 September 2026): the global write is documented as "a patch, not a replace"
     * with every field optional ({@code enabled?, mode?, params?, tenant_policy?}). It was not: {@code enabled} bound to
     * a primitive, so a patch that only changed the mode switched the rule OFF with a 204, and a patch that only
     * switched it off was refused ("mode must be 'enforce' or 'monitor', got 'null'" - measured in the integrated
     * smoke). An absent field keeps the rule's current value.
     */
    @Test
    void anAbsentFieldKeepsItsCurrentValueTheWriteIsAPatch() {
        put("pii", true, "enforce", Map.of(), HttpStatus.NO_CONTENT);

        patch("pii", Map.of("mode", "monitor"), HttpStatus.NO_CONTENT);
        GuardrailSetting row = repo.findById("pii").orElseThrow();
        assertThat(row.isEnabled()).as("a mode-only patch must not switch the rule off").isTrue();
        assertThat(row.getMode()).isEqualTo("monitor");

        patch("pii", Map.of("enabled", false), HttpStatus.NO_CONTENT);
        row = repo.findById("pii").orElseThrow();
        assertThat(row.isEnabled()).isFalse();
        assertThat(row.getMode()).as("an enabled-only patch keeps the mode").isEqualTo("monitor");
    }

    private void patch(String rule, Map<String, Object> body, HttpStatus expect) {
        var res = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/" + rule), HttpMethod.PUT, new HttpEntity<>(body), String.class);
        assertThat(res.getStatusCode()).as(String.valueOf(res.getBody())).isEqualTo(expect);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private String url(String p) {
        return "http://localhost:" + port + p;
    }

    private void put(String rule, boolean enabled, String mode, Map<String, Object> params, HttpStatus expect) {
        var res = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/" + rule), HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", enabled, "mode", mode, "params", params)), String.class);
        assertThat(res.getStatusCode()).as("PUT %s → %s", rule, res.getBody()).isEqualTo(expect);
    }
}
