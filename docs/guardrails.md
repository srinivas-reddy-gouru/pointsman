# Gateway Guardrails — Design & Plan (Week 3)

> **Status:** v0.1 complete. **Shipped:** the plug-and-play SPI + `GuardrailService` (chain,
> enforce/monitor, redact, fail-open, per-rule startup log) wired into the controller, with **9 rules** —
> input: `allowed-models`, `max-messages`, `blocked-pattern` (ReDoS-guarded), `secrets`,
> `prompt-injection-heuristic` (best-effort), `pii` (redact/block + Luhn); output: `max-response-tokens`,
> `response-blocked-pattern` (ReDoS-guarded, stream-buffered), `response-pii` (streaming buffer-and-replay).
> All audit items A-G1…A-G6 closed; guardrail assertions green.
>
> **Deliberately NOT a guardrail:** per-model prompt-size / context-window validation — that's a
> *model-dependent* check, handled by the routing-layer context-window pre-check (Week 5,
> `ModelContextWindowTable` → `ContextWindowExceededException`), not a fixed gateway rule.
> **Not built:** `OutputJsonSchemaRule` — needs a `response_format` field the DTO doesn't have yet
> (v0.2 DTO change). v0.2 = ML/external detectors (Presidio NER, jailbreak classifier, moderation) via
> the same SPI, plus per-tenant config. **Per-request `X-Guardrails` override: done** (skip list /
> `none`, gated behind `allow-request-override`).
>
> **Companion docs:** [`gateway-controls.md`](gateway-controls.md) (control-plane overview),
> [`build-plan.md`](project/plans/build-plan.md) (Week 3), [`semantic-cache.md`](semantic-cache.md) (the seam pattern
> this reuses).

## Goal

Enforce gateway-level safety and cost rules on **every request before it reaches a provider** and on
**every response before it reaches the client** — as a chain of small, independently-testable,
**plug-and-play** rules. v0.1 is pure rule-based enforcement (no ML, no new dependencies); the same
interface hosts ML/external guardrails in v0.2 without touching the engine.

### Scope

| | v0.1 (Week 3 — ship now) | v0.2 (post-launch, additive) |
|---|---|---|
| Mechanism | regex / checksum / deterministic checks | ML classifiers + external providers |
| Deps | none | Presidio, a jailbreak classifier, moderation APIs (via the policy-service) |
| Covers | message-count caps, structured-PII redaction, secrets, word/pattern blocks, model allowlist | unstructured PII (names), prompt-injection/jailbreak, toxicity/moderation, denied topics, contextual grounding |

### What it is NOT (v0.1)
- Not a content-moderation system (toxicity/hate classification) — that's a v0.2 plugin.
- Not real prompt-injection *detection* — v0.1 ships only a clearly-labelled heuristic regex rule.
- Not ML PII (names/locations) — v0.1 does structured PII only; Presidio NER is v0.2.

---

## How to read this document

This document goes from *why* to *what* to *how*, so you can stop wherever you have what you need:

- **§1 — How other gateways do guardrails.** A short survey of Bedrock, LiteLLM, and Portkey, to ground
  our design in what the field has already converged on (and to justify the choices we copied).
- **§2 — Conceptual model.** The three ideas (Stage, Action, Mode) that describe *every* guardrail.
  Read this first; the rest of the doc assumes it.
- **§3 — Detection mechanism (regex vs ML).** Why structured things (PII, secrets) use regex and
  semantic things (jailbreaks, toxicity) need ML, and how that splits v0.1 from v0.2.
- **§4 — Plug-and-play architecture.** The actual code design: the `Guardrail` interface, the engine
  that runs the chain, where it hooks into the request flow, and how streaming and fail-open work.
- **§5 — v0.1 rule catalog.** Every rule that ships now, what it checks, and its default action.
- **§6 — v0.2 plugin roadmap.** The ML/external detectors that slot into the same interface later.
- **§7 — Configuration.** The `pointsman.guardrails.*` YAML and how a rule reads its settings.
- **§8 — Observability & error shape.** Metrics, logging, and the OpenAI-compatible error a block returns.
- **§9 — File layout, build order, done-means.** Where the code lives and what "finished" meant.
- **§10 — Open decisions** and **§11 — References.**

---

## 1. How other gateways do guardrails (research)

Before designing our own, it's worth seeing where the rest of the industry landed - because the major
gateways have already converged on a small, stable set of ideas, and copying the good ones saves us
re-discovering them.

- **AWS Bedrock Guardrails** — six safeguards: content filters (hate/insults/sexual/violence/misconduct/prompt-attack), denied topics, word filters, sensitive-information (PII) filters, contextual grounding, automated reasoning. Most are ML; word filters are exact-match.
- **LiteLLM** — ships **no built-in guardrails**; it is a *plugin host* for providers (Presidio, Lakera, Pillar, Prompt Security, Bedrock, IBM FMS). Execution **modes**: `pre_call` (input, before model), `post_call` (input+output, after model), `during_call` (input, parallel with the model), `logging_only` (mask in logs, never block). Enable globally (`default_on: true`), per-request (`"guardrails": [...]`), or per-model.
- **Portkey** — native PII redaction, jailbreak detection, topic blocks; gateway open-sourced (Apache 2.0) March 2026.

Two patterns worth stealing, baked into our design below:
- **Three actions:** `block` · `redact/mask` · `monitor` (flag/log only).
- **Stage × Mode:** input vs output; enforce vs monitor (shadow). Monitor is the safe-rollout knob.

---

## 2. Conceptual model (three axes)

The whole system is easier to reason about once you see that every guardrail - the simplest length
check and the heaviest future ML classifier alike - is fully described by just three independent
choices. Internally a guardrail is a tiny object that says "I run *here*, I do *this* on a match, and
right now I mean it *this much*." Those three are:

- **Stage - *when* it runs.** `INPUT` guardrails see the request and can inspect or rewrite it before
  anything downstream (cache, provider) touches it. `OUTPUT` guardrails see the response and can
  inspect or rewrite it before the client does. A rule can run at one stage or both.
- **Action - *what* it does when its check matches.** `ALLOW` is the no-op (nothing matched).
  `BLOCK` rejects the call with an OpenAI-shaped error. `REDACT` doesn't reject - it returns a
  *modified* request/response (e.g. with PII masked) and lets the call proceed. `FLAG` is "allow but
  record", used to observe without changing behaviour.
- **Mode - *how seriously* you mean it right now.** `ENFORCE` makes the action real (it truly blocks or
  redacts). `MONITOR` is shadow mode: the rule still runs and emits a metric, but its block/redact is
  downgraded to a flag - it never actually stops or changes a request. Mode is the safe-rollout dial:
  ship a new or fuzzy rule in `MONITOR`, watch the flag metric to learn what it *would* do (and whether
  it false-positives), then flip it to `ENFORCE` once you trust it.

Keeping these three orthogonal is what makes the layer composable: the engine in §4 only has to know
about Stage/Action/Mode, never about what any individual rule actually checks - so a new rule is purely
additive.

---

## 3. Detection mechanism: regex vs ML (why, per category)

A guardrail is only as good as its detector. The rule is **match the tool to the entity** — which is
exactly what the production systems do. Regex is the *correct* tool for well-structured entities (and
is literally what Microsoft Presidio runs underneath for them); ML is required for semantic ones.

| Category | v0.1 mechanism | Why | Field precedent |
|---|---|---|---|
| Structured PII (SSN, credit card, email, phone, IP) | **regex + checksum** (Luhn for CC) | deterministic formats; checksum kills false positives | Presidio = regex pattern-recognizers + checksum for these |
| Secrets / credentials (AWS keys, JWT, private keys) | **regex + entropy** | known prefixes + high entropy | truffleHog / gitleaks / detect-secrets |
| Exact word / phrase / competitor blocks | **regex / wordlist** | literal matches | Bedrock "word filters" (exact match) |
| Length / count / model allowlist | **plain checks** | deterministic | all gateways |
| Unstructured PII (names, locations) | **ML / NER → v0.2** | can't enumerate names with regex | Presidio spaCy NER |
| Prompt injection / jailbreak | **heuristic regex (v0.1, best-effort) → ML classifier (v0.2)** | regex catches only the obvious, trivially bypassed | Lakera Guard, Meta Prompt Guard, deBERTa |
| Toxicity / content moderation | **ML → v0.2** | nuance, not keywords | OpenAI Moderation, Bedrock, Llama Guard |
| Denied topics / contextual grounding | **embeddings / model → v0.2** | semantic, not lexical | Bedrock |

**Conclusion.** v0.1 ships the categories where deterministic detection *is* the right answer
(structured PII, secrets, blocks, limits, model allowlist, output format). The ML-requiring categories
are deferred to v0.2 — but the SPI (§4) makes them drop-in, offloaded to the policy-service the same way
the cache's `summarize`/`selective` models are. The v0.1 injection rule is documented as heuristic only.

---

## 4. Plug-and-play architecture

This section is the "how" - the actual code. There are really only three moving parts, and the rest of
the section walks through each: an **interface** every rule implements (`Guardrail`, the SPI), an
**engine** that collects all the rules and runs them in order (`GuardrailService`), and a single
**hook** in the controller where that engine is invoked on the request and the response. Everything
else (modes, redaction, streaming, fail-open) is behaviour the engine layers on top.

The design goal is *open-closed*: you can add new behaviour (a new rule) without modifying existing
code. We get that the same way the rest of the codebase does (`Fingerprinter`, `ContentEmbedder`,
exception strategies): **implement one interface, annotate `@Component`, and Spring injects it into the
chain automatically - no registry, no engine change, no wiring.** A new guardrail is one new class.

```
                ┌──────────────────────── GuardrailService ────────────────────────┐
request ─▶ INPUT chain (sorted) ─▶ cache lookup ─▶ ModelRouter ─▶ OUTPUT chain ─▶ response
           MaxMessages                                            ResponsePiiRedact
           BlockedPattern                                         MaxResponseTokens
           PiiRedact  (redact → continue)                         OutputJsonSchema
           Secrets    (block → GuardrailViolationException → existing OpenAI envelope)
```

### The SPI

```java
public interface Guardrail {
    String name();                          // stable id: config + violation report + metrics tag
    Set<Stage> stages();                    // INPUT, OUTPUT, or both
    GuardrailDecision inspect(GuardrailContext ctx);
    default int order() { return 1000; }    // chain position
}

enum Stage { INPUT, OUTPUT }

record GuardrailContext(Stage stage,
                        ChatCompletionRequest request,    // always present (typed, not raw bytes)
                        ChatCompletionResponse response,  // present only at OUTPUT
                        String tenantId) {}

sealed interface GuardrailDecision permits Allow, Block, Redact {
    record Allow() implements GuardrailDecision {}
    record Block(String code, String message) implements GuardrailDecision {}
    record Redact(ChatCompletionRequest request, ChatCompletionResponse response)
            implements GuardrailDecision {}
}
```

### The engine

`GuardrailService` takes `List<Guardrail>` (Spring auto-collects every `@Component`), partitions by
stage, sorts by `order()`, and evaluates the chain:
- applies each guardrail's **mode** — a `Block` in `MONITOR` mode is downgraded to a logged + metered flag (request proceeds);
- composes **redactions** — each `Redact` feeds the modified request/response into the next guardrail;
- on a real (enforced) block, throws **`GuardrailViolationException`** (`extends GatewayException`, `isRetryable=false`) → the **existing** `GatewayExceptionHandler` renders the OpenAI error envelope. No new error plumbing.

### Integration point — typed DTOs in the controller, not a raw servlet filter

A deliberate deviation from the earlier `OncePerRequestFilter` note: the request is already
deserialized in `ChatCompletionsController`, and guardrails need the structured `messages` to inspect
and **redact per message**. A servlet filter would have to cache and re-parse the raw body and could
not redact cleanly. So `GuardrailService` is invoked from the controller exactly where cache + router
already plug in:

```
1. parse request
2. req  = guardrails.applyInput(request, tenant)    // may throw Block; may return a redacted request
3. cache lookup / ModelRouter on the (possibly redacted) request
4. resp = guardrails.applyOutput(response, req, tenant)  // may throw Block; may redact response
5. return resp
```

(Keep a thin `OncePerRequestFilter` only if a coarse pre-deserialization size cap is wanted later.)

### Streaming

Input guardrails run normally before the stream starts. Output guardrails cannot block a stream that
has already started emitting, so **v0.1: input = enforce; output = monitor-only** on the accumulated
answer at clean completion (reusing `StreamAccumulator`). This matches how Bedrock treats streaming.

### Fail-open (mandatory, invariant #1)

A guardrail throwing an *unexpected* error (especially a v0.2 external provider being down/slow) must
**never** take down traffic. The engine wraps each guardrail; an internal error degrades to `ALLOW`
plus a `gateway.guardrail.errors` metric — never a hard 500. (A deliberate `Block` is not an error.)

---

## 5. v0.1 rule catalog (rule-based, no new deps)

**Input**
| Rule | Checks | Default action | Config key |
|---|---|---|---|
| `MaxMessagesRule` | message-array size | block | `max-messages: 200` |
| `BlockedPatternRule` | regex list vs prompt text (injection phrases, banned words, competitor names, denied-topic keywords — one mechanism) | block / flag | `blocked-patterns: [...]` |
| `PiiRule` | regex + checksum: email, SSN, credit-card (Luhn), phone, IP | **redact** or block | `pii.{types,action}` |
| `SecretsRule` | regex + entropy: API keys, AWS keys (`AKIA…`), JWT, private-key headers | block | `secrets.enabled` |
| `AllowedModelsRule` | client may only call models in an allowlist | block | `allowed-models: [...]` |
| `PromptInjectionHeuristicRule` | regex for obvious overrides (**best-effort, documented as not a classifier**) | flag (default) | `injection-heuristic.{enabled,mode}` |

**Output**
| Rule | Checks | Default action |
|---|---|---|
| `MaxResponseTokensRule` | `usage.total_tokens` | block / flag |
| `ResponsePiiRule` | regex PII in the answer | redact |
| `ResponseBlockedPatternRule` | regex vs answer | block / flag |
| `OutputJsonSchemaRule` | valid JSON when the client requested JSON | flag / block |

Rules share a small `detect/` package (e.g. `Luhn`, `PiiPatterns`, `SecretPatterns`, `RegexScan`,
`BoundedCharSequence`) so the patterns/checksums are unit-tested in one place.

---

## 6. v0.2 plugin roadmap (same SPI, additive)

Each external/ML guardrail is just another `Guardrail` impl that calls out **with a timeout +
fail-open**, reusing the `CacheContextClient` pattern (heavy models live in the policy-service):

- **Presidio PII** — NER for names/locations on top of v0.1 regex (`/guard/pii`).
- **Prompt-injection / jailbreak classifier** — Lakera, Meta Prompt Guard, or a local ONNX model.
- **Content moderation / toxicity** — OpenAI Moderation endpoint, Bedrock, or Llama Guard.
- **Denied topics / contextual grounding** — embeddings / zero-shot.

None of these require changes to `Guardrail`, `GuardrailService`, or the controller — they are pure
additions, which is the whole point of designing the SPI now.

---

## 7. Configuration

```yaml
pointsman:
  guardrails:
    enabled: true
    short-circuit: true              # stop at first block, or evaluate-all for full reporting
    rules:
      max-messages:        { enabled: true,  mode: enforce, max: 200 }
      blocked-pattern:     { enabled: true,  mode: enforce, patterns: ["(?i)ignore (all|previous) instructions"] }
      pii:                 { enabled: false, mode: monitor, action: redact, types: [EMAIL, SSN, CREDIT_CARD, PHONE] }
      secrets:             { enabled: true,  mode: enforce }
      allowed-models:      { enabled: false, models: [] }
      injection-heuristic: { enabled: true,  mode: monitor }
      max-response-tokens: { enabled: true,  mode: enforce, max: 32768 }
      response-pii:        { enabled: false, mode: monitor, action: redact }
```

- **Per-request override (shipped):** the `X-Guardrails` header is a skip list (comma-separated rule
  names, or `none` to skip all). It is **ignored unless `allow-request-override: true`**, since it
  bypasses safety controls - the secure default keeps an anonymous caller from disabling guardrails
  pre-auth. Honoured skips emit `gateway.guardrail.overridden`; ignored attempts emit
  `gateway.guardrail.override_ignored`.
- **Per-tenant/per-key:** lands naturally in **Week 4** when keys resolve to a tenant.
- **Hot-reload:** thresholds/modes can be read live from the `Environment` (`/actuator/env`) later, like the cache threshold.

---

## 8. Observability & error shape

**Metrics** (per guardrail, low cardinality):
`gateway.guardrail.evaluations{name,stage}`, `…blocks{name}`, `…redactions{name}`,
`…flags{name,mode}`, `…errors{name}` (fail-open count). Monitor-mode flags tell you what *would* block
before you enforce.

**Logs:** every violation at WARN with `requestId` + `tenantId` in MDC — **redact the offending content
itself** (never log the matched PII/secret).

**Error (OpenAI-compatible, via the existing handler):**
```json
HTTP 400
{ "error": { "type": "invalid_request_error",
             "code": "guardrail_violation",
             "message": "Request rejected by gateway guardrail [secrets]: detected credential in prompt" } }
```

---

## 9. File layout, build order, done-means

```
gateway/src/main/java/dev/pointsman/gateway/guardrail/
├── Guardrail.java                    SPI (the plug point)
├── GuardrailDecision.java            sealed: Allow | Block | Redact
├── GuardrailContext.java
├── GuardrailService.java             chain eval + mode + fail-open + metrics
├── GuardrailViolationException.java  extends GatewayException → existing OpenAI envelope
├── GuardrailProperties.java          @ConfigurationProperties("pointsman.guardrails")
├── detect/                           shared, unit-tested matchers
│   ├── PiiPatterns.java  ├── SecretPatterns.java  ├── Luhn.java  ├── RegexScan.java  └── BoundedCharSequence.java
└── rules/
    ├── MaxMessagesRule.java  ├── BlockedPatternRule.java  ├── PiiRule.java
    ├── SecretsRule.java  ├── AllowedModelsRule.java  ├── PromptInjectionHeuristicRule.java
    └── MaxResponseTokensRule.java  ├── ResponsePiiRule.java  └── ResponseBlockedPatternRule.java
```

**Build order** (each step independently testable):
1. SPI + `GuardrailService` (chain, mode, fail-open) + `GuardrailViolationException` + wire into controller.
2. First input rules: `Secrets`, `BlockedPattern`, `MaxMessages` — proves plug-and-play end-to-end.
3. `PiiRule` (+ `Luhn`, redaction action) and `MaxResponseTokens` (output stage).
4. Remaining rules (mechanical).

**Done means:**
- [x] A blocking rule (secret / blocked-pattern) → 400 before any provider call.
- [x] Detected secret → 400 with the rule name in the error. *(SecretsRule)* — blocked regex pending `BlockedPatternRule`.
- [x] PII `redact` mode rewrites the prompt and the request still succeeds. *(`PiiRule` + `GuardrailInputIntegrationTest`)*
- [x] A new rule is one `@Component` class with **no edits** to `GuardrailService`.
- [x] `MONITOR` mode never blocks but emits a flag metric.
- [x] A guardrail throwing an unexpected error fails **open** (allow + error metric), proven by a test.
- [x] Each rule + each `detect/` matcher has independent unit tests.
- [x] Violations logged at WARN with `requestId`/`tenantId` (from MDC), offending content redacted (secret *type* only).

---

## 10. Open decisions

1. **Integration point** — controller/service on typed DTOs (recommended) vs raw `OncePerRequestFilter`.
2. **Redaction in v0.1** — ship `REDACT` now (recommended) vs block/flag-only until v0.2.
3. **Heuristic injection rule** — include in v0.1 labelled best-effort (recommended) vs omit to avoid a false sense of security.

Recommended: 1 = controller/service, 2 = include redact, 3 = include but default to `monitor` mode.

---

## 11. References

- AWS Bedrock Guardrails — [overview](https://aws.amazon.com/bedrock/guardrails/) · [components](https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-components.html)
- LiteLLM — [guardrail providers](https://docs.litellm.ai/docs/guardrail_providers) · [modes/config](https://docs.litellm.ai/docs/proxy/guardrails/quick_start)
- Microsoft Presidio — [analyzer (regex + NER + checksum hybrid)](https://microsoft.github.io/presidio/analyzer/)
- Portkey / Kong / LiteLLM comparison (2026) — [particula.tech](https://particula.tech/blog/ai-gateway-decision-litellm-portkey-kong-ai-gateway)
