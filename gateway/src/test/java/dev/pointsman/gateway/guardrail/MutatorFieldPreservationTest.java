package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.GuardrailResults;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.guardrail.rules.PiiProperties;
import dev.pointsman.gateway.guardrail.rules.PiiRule;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiProperties;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiRule;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 0 (guardrails v0.2) — <b>a mutator must preserve every field it doesn't claim to touch</b>.
 *
 * <p>The category this closes: a mutator that hand-rebuilds a DTO through a positional constructor
 * silently drops any component that ctor doesn't carry — the GR-2 Phase-0 finding was
 * {@code ResponsePiiRule} × {@code service_tier} (the 6-arg rebuild), and this harness's first RED
 * run showed {@code PiiRule} × {@code service_tier} on the request side too (the 5-arg rebuild —
 * the request record's own Javadoc warns every copy site must carry the tier; the redactor was an
 * uncounted copy site). The structural fix is the copy-with helper ({@code withMessages} /
 * {@code withChoices}): omission becomes impossible because nothing is re-listed.
 *
 * <p><b>Deliberately reflective</b>: the assertion iterates {@link RecordComponent}s, not a named
 * field list wearing a general name — so the NEXT component added to either DTO is covered the day
 * it appears, for every registered mutator, including fields that don't exist yet. Each mutator
 * declares its touched-set; the harness asserts the complement is {@code equals}-identical. An
 * undeclared change fails loudly.
 *
 * <p><b>Fully-populated is load-bearing</b>: a half-populated fixture passes vacuously on the
 * fields left null — so the harness first asserts every component of the fixture is non-null (the
 * assert-your-precondition discipline). Fixture content must actually trip each mutator (a
 * no-op mutation proves nothing); that too is asserted, not assumed.
 *
 * <p><b>GR-3 contract</b>: every new mutator (regex-replace, add-prefix, …) registers a case here —
 * that registration IS its preservation integration. Hand-rebuilding a DTO in a mutator is a
 * review-rejection.
 */
class MutatorFieldPreservationTest {

    /** One mutator under contract: the DTO it mutates, what it CLAIMS to touch, and how to run it. */
    record MutatorCase(String name, Record fixture, Set<String> touches,
                       Supplier<Record> mutate) {
        @Override public String toString() { return name; }
    }

    // ── the fully-populated fixtures (every component non-null and distinct) ──

    private static ChatCompletionRequest populatedRequest() {
        // The tool components are populated because the non-null precondition below is what makes
        // this pin non-vacuous - and it EARNED that on the commit that added them: the tools slice
        // left them null here and this harness failed, which is the fixture guard doing precisely
        // the job it was written for rather than a nuisance to be silenced.
        return new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatMessage("user", "mail me at jane@example.com please")),
                256,
                0.7,
                Boolean.TRUE,
                "flex",
                List.of(new ToolDefinition("function", new FunctionDefinition(
                        "lookup_customer", "find a customer", JsonNodeFactory.instance.objectNode()))),
                JsonNodeFactory.instance.textNode("auto"),
                Boolean.TRUE,
                // R5 (September 2026 review): the request controls, every one populated so this
                // pin covers them; the refused ones too, since a mutator must not drop them before
                // the door has said its 400 (the door runs first in production, but the pin is
                // about the copy, not the order)
                256,
                JsonNodeFactory.instance.arrayNode().add("END"),
                0.9, 42, 0.1, 0.2, java.util.Map.of("50256", -100), Boolean.TRUE, 3,
                JsonNodeFactory.instance.objectNode().put("type", "json_object"),
                1,
                JsonNodeFactory.instance.objectNode().put("voice", "alloy"),
                JsonNodeFactory.instance.arrayNode().add("text"),
                JsonNodeFactory.instance.objectNode().put("type", "content"),
                JsonNodeFactory.instance.objectNode());
    }

    private static ChatCompletionResponse populatedResponse() {
        return new ChatCompletionResponse(
                "resp-1",
                "chat.completion",
                1_234L,
                "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "reach jane@example.com"), "stop")),
                new Usage(3, 5, 8),
                "flex",
                new GuardrailResults(List.of("earlier-rule"), Map.of("earlier-rule", 1), List.of()),
                "gpt-4o-mini-2024-07-18");
    }

    // ── the registered mutators (GR-3's mutators add cases HERE — that's the integration) ──

    static List<MutatorCase> mutators() {
        ChatCompletionRequest req = populatedRequest();
        ChatCompletionResponse resp = populatedResponse();
        return List.of(
                new MutatorCase("pii (input redaction)", req, Set.of("messages"), () -> {
                    var rule = new PiiRule(new PiiProperties(true, "enforce", "redact", List.of("EMAIL")));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, req, null, "_anon"));
                    assertThat(d).as("the fixture must actually trip the mutator — a no-op proves nothing")
                            .isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request();
                }),
                new MutatorCase("response-pii (output redaction)", resp, Set.of("choices"), () -> {
                    var rule = new ResponsePiiRule(new ResponsePiiProperties(true, "enforce", List.of("EMAIL")));
                    var d = rule.inspect(new GuardrailContext(Stage.OUTPUT, req, resp, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).response();
                }),
                // ── GR-3 Pack 3: registration here IS the preservation integration ──
                new MutatorCase("regex-replace (input mutator)", req, Set.of("messages"), () -> {
                    var rule = new dev.pointsman.gateway.guardrail.rules.MutatorRules.RegexReplaceRule(
                            new dev.pointsman.gateway.guardrail.rules.MutatorRules.RegexReplaceProperties(
                                    true, "enforce", "jane", "[MASKED]"));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, req, null, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request();
                }),
                // add-prefix (system target) changes the message list's SHAPE — a message is ADDED,
                // not just rewritten. The touched-set vocabulary is component-level, so "messages"
                // honestly covers content AND count: the harness's touched-actually-changed assert
                // sees the size change, and every OTHER component is still swept. No special case.
                new MutatorCase("add-prefix (message-list shape change)", req, Set.of("messages"), () -> {
                    var rule = new dev.pointsman.gateway.guardrail.rules.MutatorRules.AddPrefixRule(
                            new dev.pointsman.gateway.guardrail.rules.MutatorRules.AddPrefixProperties(
                                    true, "enforce", "Be concise.", "system"));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, req, null, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    var mutated = ((GuardrailDecision.Redact) d).request();
                    assertThat(mutated.messages()).as("the shape change is real: one message added")
                            .hasSize(req.messages().size() + 1);
                    return mutated;
                }),
                // ── GR-4: the webhook's transform is content-level BY CONTRACT — this case is what
                // keeps an EXTERNAL service from stripping service_tier from outside the codebase
                // (the category Step 0 closed must not reopen through the seam). Fake transport:
                // deterministic canned transform, no HTTP.
                new MutatorCase("webhook (external transform, input)", req, Set.of("messages"), () -> {
                    var rule = new dev.pointsman.gateway.guardrail.rules.WebhookGuardrail(
                            new dev.pointsman.gateway.guardrail.rules.WebhookGuardrail.WebhookProperties(
                                    true, "enforce", "https://hook.example/check", null, null, 1_000, false),
                            (url, hn, hv, body, t) -> """
                                    {"verdict":true,"data":{"count":1},
                                     "transformed":{"messages":[{"role":"user","content":"[externally rewritten]"}]}}""");
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, req, null, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request();
                }),
                // ── GR-5: the engine swap must not reopen the Step-0 category — presidio-engine
                // variants of both PII cases, driven by a fake engine returning canned redactions
                // (deterministic, no HTTP). The regex cases above stay untouched.
                new MutatorCase("pii via presidio engine (input)", req, Set.of("messages"), () -> {
                    dev.pointsman.gateway.guardrail.detect.PiiEngine fake = new dev.pointsman.gateway.guardrail.detect.PiiEngine() {
                        @Override public dev.pointsman.gateway.guardrail.detect.PiiPatterns.RedactionResult redact(
                                String text, Set<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> types) {
                            return new dev.pointsman.gateway.guardrail.detect.PiiPatterns.RedactionResult(
                                    "[REDACTED_EMAIL] canned", true, 1);
                        }
                        @Override public java.util.Optional<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> detect(
                                String text, Set<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> types) {
                            return java.util.Optional.empty();
                        }
                    };
                    var rule = new PiiRule(new PiiProperties(true, "enforce", "redact", List.of("EMAIL")), fake);
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, req, null, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request();
                }),
                new MutatorCase("response-pii via presidio engine (output)", resp, Set.of("choices"), () -> {
                    dev.pointsman.gateway.guardrail.detect.PiiEngine fake = new dev.pointsman.gateway.guardrail.detect.PiiEngine() {
                        @Override public dev.pointsman.gateway.guardrail.detect.PiiPatterns.RedactionResult redact(
                                String text, Set<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> types) {
                            return new dev.pointsman.gateway.guardrail.detect.PiiPatterns.RedactionResult(
                                    "[REDACTED_EMAIL] canned", true, 1);
                        }
                        @Override public java.util.Optional<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> detect(
                                String text, Set<dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type> types) {
                            return java.util.Optional.empty();
                        }
                    };
                    var rule = new ResponsePiiRule(new ResponsePiiProperties(true, "enforce", List.of("EMAIL")), fake);
                    var d = rule.inspect(new GuardrailContext(Stage.OUTPUT, req, resp, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).response();
                }),
                new MutatorCase("webhook (external transform, output)", resp, Set.of("choices"), () -> {
                    var rule = new dev.pointsman.gateway.guardrail.rules.WebhookGuardrail(
                            new dev.pointsman.gateway.guardrail.rules.WebhookGuardrail.WebhookProperties(
                                    true, "enforce", "https://hook.example/check", null, null, 1_000, false),
                            (url, hn, hv, body, t) -> """
                                    {"verdict":true,"transformed":{"choices":["[externally rewritten]"]}}""");
                    var d = rule.inspect(new GuardrailContext(Stage.OUTPUT, req, resp, "_anon"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).response();
                }));
    }

    // ── the contract ──────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0} preserves every component outside its touched-set")
    @MethodSource("mutators")
    void mutatorPreservesEveryUntouchedComponent(MutatorCase c) throws Exception {
        // Precondition: FULLY populated — a null component would make its preservation vacuous.
        for (RecordComponent rc : c.fixture().getClass().getRecordComponents()) {
            assertThat(rc.getAccessor().invoke(c.fixture()))
                    .as("fixture component '%s' must be non-null or this pin is vacuous on it", rc.getName())
                    .isNotNull();
        }
        // Sanity: the declared touched-set names real components (a typo would silently widen the sweep).
        Set<String> componentNames = new java.util.HashSet<>();
        for (RecordComponent rc : c.fixture().getClass().getRecordComponents()) {
            componentNames.add(rc.getName());
        }
        assertThat(componentNames).containsAll(c.touches());

        Record mutated = c.mutate().get();

        int untouchedChecked = 0;
        boolean touchedActuallyChanged = false;
        for (RecordComponent rc : c.fixture().getClass().getRecordComponents()) {
            Object before = rc.getAccessor().invoke(c.fixture());
            Object after = rc.getAccessor().invoke(mutated);
            if (c.touches().contains(rc.getName())) {
                touchedActuallyChanged |= !before.equals(after);
                continue;
            }
            assertThat(after)
                    .as("[%s] component '%s' is OUTSIDE the declared touched-set %s and must survive "
                            + "the mutation verbatim — a positional-ctor rebuild drops exactly this",
                            c.name(), rc.getName(), c.touches())
                    .isEqualTo(before);
            untouchedChecked++;
        }
        assertThat(untouchedChecked).as("the complement must be non-empty or the pin checks nothing")
                .isGreaterThan(0);
        assertThat(touchedActuallyChanged)
                .as("the declared touched-set must actually change — otherwise the mutation was a no-op "
                        + "and preservation was proven on nothing").isTrue();
    }
}
