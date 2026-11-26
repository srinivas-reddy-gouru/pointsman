# Guardrail design

A guardrail can inspect input before a model sees it, or inspect output after the model has generated it. These are different moments. Redacting input can prevent disclosure; blocking output cannot undo provider work or erase its cost.

We designed policy composition and streaming delivery around that distinction. The gateway must be explicit about what it has inspected before it sends bytes to the client.

<div class="architecture-context">Engineering story · v1 implementation · Future work is labelled separately</div>

## Put inspection at the boundary it can actually control

Take a prompt containing a private account number. An input rule can redact it before the effective request reaches caching or a provider. Now take an answer that reveals the same number after generation. An output rule can prevent delivery if it sees the complete answer in time, but cannot undo the provider call. These are different protections with different latency and billing consequences.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="guardrail-placement.svg" alt="Guardrail placement: admitted input passes ordered input policies before cache identity and provider work. Complete output or cached replay passes output policy before delivery. External moderation is a separate content-transfer dependency; audit recording is not the enforcement decision." loading="lazy" />
</div>

*The arrows mark what content has crossed each boundary. Redaction before provider dispatch prevents that original content from crossing; output blocking happens after provider work.*

The working request matters. In enforce mode an earlier redaction changes what later rules and cache-key construction see. In monitor mode a match records what would have happened without silently modifying the prompt. A request that passes monitor traffic therefore has not been proven safe under enforce behavior; switching modes can change both the content and whether the call is allowed at all.

## Streaming forces an architectural choice

With live SSE, the client can act on a prefix before the final answer exists. A rule requiring the complete answer cannot certify that prefix in advance. Pointsman's full-response enforcement path buffers, checks and then replays SSE. The user still receives an SSE-formatted response, but its first-byte timing is different from live forwarding.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="guardrail-stream-timelines.svg" alt="Two streaming timelines: live forwarding delivers chunks while the provider is generating; full-response enforcement waits for completion, evaluates the complete result and only then replays or refuses. Already delivered live bytes cannot be recalled." loading="lazy" />
</div>

*The timelines are conceptual, not measured durations. Formatting a buffered response as SSE does not make it incremental whole-answer enforcement.*

That difference belongs in a tuning guide. Buffering consumes memory and delays the first delivered token; removing it changes what the rule can enforce. If a latency target conflicts with a full-answer policy, the decision is about policy semantics, not merely increasing a timeout.

### Structured output makes naïve redaction unsafe

A tool call is more than a paragraph. Editing a string inside JSON can make its arguments invalid or alter the operation it requests. The gateway may refuse rather than manufacture a different command. It does not execute the tool. Treat tool-only answers, mixed text/tool streams and ordinary text as distinct fixtures when validating a rule.

<details><summary>What development hardened around external checks</summary><p>The recorded changes revalidate administrator-configured guardrail destinations on every call and stop following redirects. The reason is that a URL accepted earlier is not proof that its eventual destination is permitted now, especially for stored or upgraded configurations. This is separate from judging the content: an allowed endpoint can still time out or return an unusable moderation result.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="guardrails"></div>

<span id="design-decisions"></span>

## Why guardrails change the response path

Input policies operate on the working request before cache keys and provider execution. Enforced redaction changes that request; monitor mode records a decision without applying the edit. Ordered rules see the current working content, so composition order is part of behavior rather than an implementation detail.

Output rules that need the complete answer require buffering before release. This sacrifices first-token latency and uses memory, but it avoids claiming that already-delivered text can be recalled. Ordinary live streaming, buffered enforcement and replay of a complete cache entry therefore need separate checks.

For structured tool calls, blindly replacing text can corrupt JSON or alter a tool's meaning. The gateway may refuse instead of returning malformed arguments. A broader incremental stream inspector would need to define what it can prove about a prefix; it is not equivalent to full-answer inspection.

### Dependency errors need an explicit policy

External moderation creates another timeout and another data-transfer boundary. Enforcing policies generally refuse when they cannot establish a decision unless an explicit fail-open setting changes that contract. Monitoring policies can record degraded inspection. Asynchronous audit delivery is useful evidence, but it must not become the mechanism that decides whether unsafe content was already sent.

## Policy composition

The service builds ordered input and output chains from registered rules. Effective settings combine global policy with tenant/workspace scope and the applicable policy mode. Tightening rules prevent a lower scope from casually weakening a required control. An explicitly permitted tenant-relaxation policy is different from the default restrict-only posture. Request overrides are separately gated and cannot be assumed available.

| Mode | Policy result | Error behavior |
|---|---|---|
| Monitor | Record what would have happened without enforcing the block/redaction | Continue with degraded disclosure when a check fails |
| Enforce | Apply a refusal or redaction to the working request/response | Refuse on rule failure unless the applicable global setting explicitly permits fail-open |

Live configuration changes use snapshots and change notifications. Some unsafe-to-hot-reload parameters, such as regex-bearing settings, have stricter write behavior; consult the supported configuration surface rather than treating every field as dynamic.

## Request flow

1. Admission establishes the caller, permissions and reservations before input inspection.
2. Resolve the effective policy and allowed request override.
3. Run enabled input rules in order. Enforced redaction modifies the working request seen by later rules and cache-key construction. Monitoring does not silently rewrite the prompt.
4. On a miss, route and call the provider; on a hit, validate the cached response for this caller.
5. Run output policy for a complete response or replay. A blocked response is not delivered as a successful completion, but upstream work already incurred still belongs in settlement.

Native checks examine supported content and tool-call arguments. Redacting a value inside structured tool arguments can require refusal instead of rewriting JSON into a potentially different command. The gateway does not execute those tools.

## Streaming is a separate delivery decision

A live stream cannot retract bytes already sent. When an enforcing output rule needs a full response, the controller buffers the provider result, checks it and replays SSE. This trades time to first byte and memory for enforceable whole-response policy.

A cache replay also has a complete response available for checks. Ordinary live SSE does not acquire a full-response output pass merely because an output rule exists in monitor mode. Do not describe these three paths as equivalent coverage.

## Dependencies and trust

Local rules include bounded text/regex checks, PII/secrets handling and response-shape checks. Optional external moderation, webhook or analyzer integrations add network latency and send the configured content to that service. Their availability and data handling belong to the deployment's threat model.

Evidence recording is asynchronous and separate from enforcement. Losing an audit row does not turn a denied request into an allowed one, and a recorded event is not proof that all content was inspected. Body mirroring of results is opt-in; use the documented response headers and operator metrics.

## Failures and operational checks

An enforced violation returns a guardrail refusal. An enforcing rule that cannot evaluate generally returns `guardrail_unavailable` unless explicit fail-open policy applies. Monitoring errors remain observable rather than pretending the check passed. External deadlines and regex budgets bound work but cannot make external vendors or heuristic detection perfect.

Test the same rule in monitor and enforce, a deliberate dependency timeout, a redacted input, a tool-call-only response, a cache hit and a streaming request. Verify effective scope settings and whether delivery was live or buffered. Do not use production-sensitive prompts in public documentation examples.

Implementation anchors: `guardrail/GuardrailService`, `GuardrailText`, `settings/GuardrailResolver`, rule implementations, and the controller's stream/replay branches. See [rule catalogue](../guardrails.md), [guardrail setup](../how-to/write-and-enforce-a-guardrail.md), [response headers](../reference/response-headers.md) and [security](../security.md).

## What the development work protects

We separate input mutation, replay eligibility and output delivery so a cache hit cannot bypass the current response policy. We also preserve incurred usage when generated output is blocked. Otherwise “the client saw no answer” could be mistaken for “the provider did no work.”

The qualification exercised the configured delivery and accounting paths. It does not certify every moderation vendor, rule configuration or adversarial prompt, and it is not a universal safety guarantee. Operators must test their own rules with both allowed and denied examples. [Guardrail setup](../how-to/write-and-enforce-a-guardrail.md) · [Cancellation and billing](../cancellation-and-billing.md)

## Test a policy before it changes live behavior

### Pointsman dry-run exercise

Configure a disposable `contains` rule using the [guardrail workflow](../how-to/write-and-enforce-a-guardrail.md), then send a matching and a nonmatching example to the dry-run endpoint. The sample below contains an invented marker rather than private customer content.

```bash
curl --fail-with-body -sS -X POST "$POINTSMAN_URL/admin/guardrails/dry-run" \
  -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD" \
  -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"user","content":"Explain project-example-marker."}]}'
```

Dry-run reports what local rules would do. External integrations are not called and appear as not evaluated; this is not a test of a moderation vendor's latency or availability. Read effective configuration after each edit, because a successful write alone does not prove you supplied the intended nested parameters. Then exercise monitor and enforce behavior in an isolated mock-provider environment, including cache replay and streaming.

### A test matrix for another gateway

| Fixture | What it should establish |
|---|---|
| Matching and nonmatching input | Rule polarity and a genuine positive control |
| Redaction followed by a second rule | Later rules inspect the intended working content |
| Cache hit after a policy change | Reuse cannot bypass current output policy |
| Full-answer output refusal | No forbidden answer delivered; incurred usage preserved |
| Tool-call-only response | Structured fields are inspected without inventing a new command |
| Moderation service timeout | Configured enforcement error policy, not an assumed pass |

Use these fixtures to define coverage before claiming “streaming guardrails.” State whether a test observed a whole response, a prefix, or only input. Those statements tell application developers what they can safely depend on.


## What we plan to improve

We want policy-specific latency and buffering measurements in the tuning workflow, plus clearer explanations when a rule changes streaming into buffered delivery. Incremental output inspection and richer structured-content policies are proposed design work; they must state their prefix guarantees rather than claim full-answer enforcement before the answer exists.
