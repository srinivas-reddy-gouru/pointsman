package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.JsonSchemaRule;
import dev.pointsman.gateway.guardrail.rules.OutputCheckRules;
import dev.pointsman.gateway.guardrail.rules.ValidUrlsRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * GR-3 Pack 2 — the deterministic OUTPUT checks, table-driven: both sides per rule, the {@code not}
 * inversions, fence-awareness, and the valid-urls discipline pins:
 * <ul>
 *   <li><b>M-NO-REAL-DNS</b> — every resolution pin drives an injected {@link
 *       ValidUrlsRule.HostResolver} fake (instant-false, instant-true, latch-blocked). The estate
 *       never performs a real DNS lookup — the LinTS-RNG / RpmBurn-clock seam lesson, DNS form.</li>
 *   <li><b>M-BUDGET-BOUNDS-THE-CALLER</b> — a latch-blocked (never-returning) resolver blows the
 *       tiny budget and the CALLER gets control back promptly INCLUDING the throw path (the
 *       abandon-don't-await exit): asserted with a wall-clock bound far below what awaiting the
 *       blocked lookup would cost.</li>
 *   <li><b>M-OVERFLOW-THROWS</b> — URL number max-urls+1 must not pass silently unvalidated (the
 *       attacker-stuffs-clean-links evasion): overflow throws into GR-1's ruled fail-behavior,
 *       same as the blown budget.</li>
 *   <li><b>M-ZERO-OUTBOUND-PARSE-PATHS</b> — malformed-URL blocks and resolve:false pass without a
 *       single resolver call (a counting fake + the SecurityGuard zero-outbound idiom).</li>
 * </ul>
 * In the {@code guardrail} package for consistency with the Pack-1 table (no setters needed here —
 * all boot-config + ctor seams).
 */
class DeterministicPack2RulesTest {

    private static ChatCompletionResponse resp(String... contents) {
        List<ChatChoice> choices = new java.util.ArrayList<>();
        for (int i = 0; i < contents.length; i++) {
            choices.add(new ChatChoice(i, new ChatMessage("assistant", contents[i]), "stop"));
        }
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini", choices,
                new dev.pointsman.gateway.api.dto.Usage(1, 1, 2));
    }

    private static GuardrailContext output(ChatCompletionResponse r) {
        return new GuardrailContext(Stage.OUTPUT,
                new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", "q")), 64, 0.0, false),
                r, "_anon");
    }

    // ── builders ─────────────────────────────────────────────────────────────

    private static OutputCheckRules.NotNullRule notNull() {
        return new OutputCheckRules.NotNullRule(new OutputCheckRules.NotNullProperties(true, "enforce"));
    }

    private static OutputCheckRules.JsonKeysRule jsonKeys(String operator, boolean not, String... keys) {
        return new OutputCheckRules.JsonKeysRule(new OutputCheckRules.JsonKeysProperties(
                true, "enforce", List.of(keys), operator, not));
    }

    private static OutputCheckRules.ContainsCodeRule containsCode(String language, boolean not) {
        return new OutputCheckRules.ContainsCodeRule(new OutputCheckRules.ContainsCodeProperties(
                true, "enforce", language, not));
    }

    private static JsonSchemaRule jsonSchema(String schema) {
        return new JsonSchemaRule(new JsonSchemaRule.JsonSchemaProperties(true, "enforce", schema));
    }

    private static final String NAME_REQUIRED_SCHEMA = """
            {"type":"object","required":["name"],"properties":{"name":{"type":"string"}}}""";

    private static ValidUrlsRule validUrls(ValidUrlsRule.HostResolver resolver, int maxUrls, int budgetMs) {
        return new ValidUrlsRule(new ValidUrlsRule.ValidUrlsProperties(true, "enforce", true, maxUrls, budgetMs),
                resolver);
    }

    // ── the fire / quiet tables (pure-text rules) ────────────────────────────

    record Row(String label, Guardrail rule, ChatCompletionResponse response) {
        @Override public String toString() { return label; }
    }

    static List<Row> fires() {
        return List.of(
                new Row("not-null fires on blank content", notNull(), resp("")),
                new Row("json-keys/all fires when a key is missing", jsonKeys("all", false, "name", "age"),
                        resp("{\"name\":\"x\"}")),
                new Row("json-keys/all fires on non-JSON (keys demand JSON first)",
                        jsonKeys("all", false, "name"), resp("just prose")),
                new Row("json-keys/none fires when a banned key IS present", jsonKeys("none", false, "secret"),
                        resp("{\"secret\":1}")),
                new Row("json-keys NOT fires when the condition holds (inverted)",
                        jsonKeys("all", true, "name"), resp("{\"name\":\"x\"}")),
                new Row("contains-code fires on a fenced block", containsCode("", false),
                        resp("here:\n```python\nprint(1)\n```")),
                new Row("contains-code/language fires only on that language", containsCode("python", false),
                        resp("```python\nprint(1)\n```")),
                new Row("contains-code NOT fires when no fence (must-contain-code)", containsCode("", true),
                        resp("no code at all")),
                new Row("json-schema fires on schema violation", jsonSchema(NAME_REQUIRED_SCHEMA),
                        resp("{\"age\":3}")),
                new Row("json-schema fires on non-JSON", jsonSchema(NAME_REQUIRED_SCHEMA), resp("prose")),
                new Row("json-schema fires through a markdown fence", jsonSchema(NAME_REQUIRED_SCHEMA),
                        resp("```json\n{\"age\":3}\n```")));
    }

    static List<Row> staysQuiet() {
        return List.of(
                new Row("not-null quiet on real content", notNull(), resp("an answer")),
                new Row("json-keys/all quiet when every key present", jsonKeys("all", false, "name"),
                        resp("{\"name\":\"x\",\"extra\":1}")),
                new Row("json-keys/none quiet when no banned key", jsonKeys("none", false, "secret"),
                        resp("{\"name\":\"x\"}")),
                new Row("json-keys NOT quiet when the condition fails (inverted)",
                        jsonKeys("all", true, "name"), resp("{\"age\":3}")),
                new Row("contains-code quiet without a fence", containsCode("", false), resp("plain text")),
                new Row("contains-code/language quiet on a DIFFERENT language", containsCode("python", false),
                        resp("```java\nint x;\n```")),
                new Row("json-schema quiet on conforming JSON", jsonSchema(NAME_REQUIRED_SCHEMA),
                        resp("{\"name\":\"x\"}")),
                new Row("json-schema quiet through a conforming fence", jsonSchema(NAME_REQUIRED_SCHEMA),
                        resp("```json\n{\"name\":\"x\"}\n```")),
                new Row("json-schema UNCONFIGURED is a no-op even on garbage", jsonSchema(""), resp("prose")),
                new Row("json-schema BAD schema is a (loud) no-op — never fails traffic on an operator typo",
                        jsonSchema("{not json"), resp("prose")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fires")
    void fireSide(Row row) {
        assertThat(row.rule().inspect(output(row.response())))
                .as("%s must FIRE", row.label()).isInstanceOf(GuardrailDecision.Block.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("staysQuiet")
    void noFireSide(Row row) {
        assertThat(row.rule().inspect(output(row.response())))
                .as("%s must stay QUIET", row.label()).isEqualTo(GuardrailDecision.ALLOW);
    }

    // ── valid-urls: the discipline pins (deterministic fakes — NEVER real DNS) ──

    @Test
    @DisplayName("valid-urls fires when a host does not resolve — via the injected fake, never real DNS")
    void nonResolvingHostBlocks() {
        AtomicInteger calls = new AtomicInteger();
        ValidUrlsRule rule = validUrls(host -> { calls.incrementAndGet(); return false; }, 10, 2_000);
        assertThat(rule.inspect(output(resp("see https://gone.example.invalid/path"))))
                .isInstanceOf(GuardrailDecision.Block.class);
        assertThat(calls.get()).as("the FAKE resolved it — zero real DNS").isEqualTo(1);
    }

    @Test
    @DisplayName("valid-urls quiet when every host resolves (fake instant-true)")
    void resolvingHostsPass() {
        ValidUrlsRule rule = validUrls(host -> true, 10, 2_000);
        assertThat(rule.inspect(output(resp("both https://a.example/x and https://b.example/y ok"))))
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    @Test
    @DisplayName("M-ZERO-OUTBOUND-PARSE-PATHS: malformed-URL block and resolve:false make ZERO resolver calls")
    void parsePathsMakeZeroResolverCalls() {
        AtomicInteger calls = new AtomicInteger();
        ValidUrlsRule.HostResolver counting = host -> { calls.incrementAndGet(); return true; };

        ValidUrlsRule rule = validUrls(counting, 10, 2_000);
        assertThat(rule.inspect(output(resp("bad https://exa mple..bad and https://[not-a-host"))))
                .as("malformed blocks BEFORE any resolution").isInstanceOf(GuardrailDecision.Block.class);
        dev.pointsman.gateway.testkit.SecurityGuard.assertNoOutboundEffect("malformed-url parse path", calls.get());

        ValidUrlsRule parseOnly = new ValidUrlsRule(
                new ValidUrlsRule.ValidUrlsProperties(true, "enforce", false, 10, 2_000), counting);
        assertThat(parseOnly.inspect(output(resp("https://fine.example/ok"))))
                .isEqualTo(GuardrailDecision.ALLOW);
        dev.pointsman.gateway.testkit.SecurityGuard.assertNoOutboundEffect("resolve:false path", calls.get());
    }

    @Test
    @DisplayName("M-BUDGET-BOUNDS-THE-CALLER: a never-returning resolver blows the budget and control returns promptly — including the throw path")
    void blownBudgetThrowsPromptly() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        ValidUrlsRule rule = validUrls(host -> {
            try {
                never.await();   // a resolver that never answers (the un-interruptible native call, simulated)
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        }, 10, 150);

        long t0 = System.nanoTime();
        assertThatThrownBy(() -> rule.inspect(output(resp("https://slow.example/a"))))
                .as("blown budget = the check couldn't run → GR-1's fail-behavior decides")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("budget");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(elapsedMs)
                .as("the budget bounds the CALLER — the abandon-don't-await exit must not wait out "
                        + "the blocked lookup (generous 2s ceiling on a 150ms budget; an awaiting "
                        + "close() would hang until the latch that never opens)")
                .isLessThan(2_000);
        never.countDown();   // release the orphaned virtual thread — it finishes harmlessly
    }

    @Test
    @DisplayName("M-OVERFLOW-THROWS: URL max-urls+1 must not pass silently unvalidated — overflow is couldn't-fully-run")
    void capOverflowThrowsInsteadOfSilentPartial() {
        AtomicInteger calls = new AtomicInteger();
        ValidUrlsRule rule = validUrls(host -> { calls.incrementAndGet(); return true; }, 2, 2_000);
        assertThatThrownBy(() -> rule.inspect(output(resp(
                "https://a.example/1 then https://b.example/2 then https://evil.example/3"))))
                .as("an attacker must not evade by stuffing clean links ahead of the bad one")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-urls");
        assertThat(calls.get()).as("overflow detected BEFORE any resolution work").isZero();
    }
}
