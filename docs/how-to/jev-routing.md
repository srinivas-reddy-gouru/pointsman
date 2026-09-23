# Jev task routing (experimental, opt-in)

Jev can classify what a conversation asks for. Pointsman uses that label to apply
an operator-supplied model ranking within the candidates already permitted by
routing policy. This is task-aware selection, not evidence that the selected
model is optimal. It does not learn model quality, alter budget enforcement, or
replace the existing bandit strategies.

Implementation candidate: verification pending. Do not advertise production
qualification or measured savings for this feature. It is disabled by default;
no Jev client or strategy bean is created while disabled. No default group uses it.

## Request flow

```mermaid
flowchart TD
    A[Resolve model group and existing candidate filters] --> B{Family preference or session affinity selects?}
    B -->|Yes| P[Existing provider path]
    B -->|No: group uses jev| C{Tenant explicitly allowed and multiple models eligible?}
    C -->|No| F[First eligible candidate]
    C -->|Yes| H{Validated task hint?}
    H -->|Yes| M[Apply configured task model ranking]
    H -->|No| I[Check complete text context, characters, messages and serialized bytes]
    I --> J[Immediate capacity, RPM, lifetime and circuit checks]
    J --> K[One bounded Jev call per request]
    K --> L[Validate version, schema, probabilities and confidence]
    L --> M
    I -->|Unsupported or too large| F
    J -->|Refused| F
    K -->|Error or deadline| F
    L -->|Unknown or low confidence| F
    M -->|Eligible match| P
    M -->|No eligible match| F
    F --> P
```

The normal provider admission and settlement path still runs. Jev cannot authorize
models, raise budgets or reopen unavailable deployments. Candidate ordering
within the same concrete model remains the existing order. Model mappings select
concrete model IDs; they do not introduce new candidates or choose credentials.
Family preference and session affinity keep their existing precedence.

The question vocabulary is `code`, `summarize`, `extract`, `reasoning`, `knowledge`,
`chat` and `unknown`. Question version is `task-v1`, with model version pinned
initially to `jev-1.13.0`. A validated `X-Task-Type` hint avoids the external call.

An accepted classification includes all supplied text messages, including system
and developer messages. Oversized conversations are skipped, never truncated.
Messages with images, tool calls/results or reasoning content are skipped. Requests
with declared tools do not send a partial conversation for remote classification.
An explicit task hint can still apply the mapping without a remote call.

## Configure deliberately

Enabling exports accepted conversation text to the configured TypeSafe endpoint.
Obtain the necessary tenant permission and review the provider's current data
handling terms before enabling. No prompt, credential or remote error body is
logged by this integration. Requests are not retried or redirected.

1. Set `POINTSMAN_JEV_API_KEY` through your deployment's secret mechanism.
2. Set `POINTSMAN_JEV_ALLOWED_TENANTS` to explicit tenant IDs (comma separated).
   There is no wildcard; `_anon` is an explicit opt-in if authentication is disabled.
3. Provide evaluated task rankings and set `strategy: jev` on an existing group
   in your operator routing configuration. For example, merge this into that
   configuration, replacing the model IDs and group with your actual catalog:

```yaml
pointsman:
  jev:
    task-models:
      code: [your-code-model, your-general-model]
      summarize: [your-economy-model, your-general-model]
      reasoning: [your-analysis-model, your-general-model]
  routing:
    groups:
      your-existing-group:
        strategy: jev
        # Keep this group's existing candidate definitions here.
```

Check the existing `routing.yml` group schema when editing. Use an additional
Spring YAML configuration file or the existing configuration-management path;
this example is a fragment, not a complete runnable deployment.
4. Set `POINTSMAN_JEV_ENABLED=true` and restart. Missing credentials, tenant
   allowlist or mappings refuse startup. Properties are bound at startup; restart
   after changing Jev limits, key, allowlist or mappings.

With Jev enabled, abstention uses the first eligible candidate. With Jev disabled,
a group still naming `jev` uses the registry's existing default-strategy fallback
and warning, just like other disabled strategies. For deterministic rollback,
change the group's strategy to `priority` as well as disabling Jev.

## Explicit bounds and accounting

Every setting is listed in `docker/.env.example`, with placeholders in
`gateway/src/main/resources/routing.yml`. Defaults are initial operating choices,
not latency guarantees or calibrated quality thresholds.

| Setting (`POINTSMAN_JEV_` prefix) | Default | Scope |
| --- | --- | --- |
| ENABLED | false | External calls disabled |
| ENDPOINT | https://api.typesafe.ai/v1/systemone | HTTPS, no redirects |
| MODEL | jev-1.13.0 | Pinned model version |
| API_KEY / ALLOWED_TENANTS | empty | Explicit export opt-in |
| TIMEOUT_MS / CONNECT_TIMEOUT_MS | 750 / 250 | Whole HTTP exchange / connection |
| MAX_CONCURRENT | 4 | Immediate refusal, no admission queue |
| REQUESTS_PER_MINUTE | 600 | Rolling minute of admitted attempts |
| MAX_CALLS_PER_PROCESS | 10000 | Lifetime admitted attempts |
| BREAKER_FAILURES / BREAKER_OPEN_MS | 5 / 10000 | Consecutive failures / probe cooldown |
| MAX_INPUT_CHARACTERS / MAX_MESSAGES | 8000 / 32 | UTF-16 characters / complete messages |
| MAX_REQUEST_BYTES / MAX_RESPONSE_BYTES | 16384 / 16384 | Serialized request / streamed body |
| MINIMUM_CONFIDENCE | 0.8 | Provisional abstention threshold |
| PROBABILITY_TOLERANCE | 0.000001 | Distribution validation rounding |

Attempt/rate/concurrency limits and the circuit breaker are shared across tenants
inside one gateway process, reset on restart, and multiply with replicas. They are
not an account-wide budget. Allocate the account's current limits across replicas
and leave headroom for other callers. The finite lifetime allowance intentionally
falls back after exhaustion; increase it explicitly only after reviewing usage.

Jev calls are operator overhead and are NOT charged to the existing tenant model
usage ledger. Provider-reported input tokens are exported; timeouts or invalid
usage increment an unverified-usage counter. These counters are operational
telemetry, not durable billing. An uncertain call may still incur provider charges.
Use provider billing/account limits for financial reconciliation. Do not describe
this feature as enforcing an all-in tenant budget that includes classification.

The request-local memo retains both successful assessments and abstentions across
tier decisions. Separate requests are never memoized together. There is no shared
classification cache, distributed rate limit, shadow mode or model-quality learner
in this first slice.

Metrics: `pointsman.jev.calls`, `.duration`, `.input.tokens`, `.usage.unverified`,
`.confidence`, and `.decisions{reason=...}`. Reason tags have a fixed vocabulary;
no tenant, prompt or remote error string becomes a metric tag. Decision provenance
carries the question version and selection/fallback reason. Model version is pinned
in configuration. Classification confidence is not a bandit reward.

## Acceptance before enabling for launch traffic

The mocked protocol/fault tests and full estates must pass first. Then use a
separately approved, bounded evaluation with credentials and non-sensitive prompts:

- Human-labeled held-out tasks, including ordinary writing versus code, mixed
  intent, multilingual input, misleading instructions, long and unsupported input.
- Compare current routing, explicit task hints and Jev using the same available
  models. Measure classification confusion/abstention AND final response quality.
- Report downstream model cost plus classification cost and unknown usage;
  measure p50/p95/p99 added latency from the actual deployment region.
- Check load, 429s, deadlines, loss of the classifier and fallback quality. Defaults
  permit only 10 attempts/second on average per replica; they do not classify every
  request of a 50 RPS or 200 RPS gateway workload.
- Calibrate confidence and task rankings on development data, freeze them, then
  evaluate held-out data. Only publish savings and quality supported by those runs.

Keep the existing resource qualification candidate separate until this branch is
verified. The one-second pressure collector, workload timing receipt, live driver
integration, sufficient reclaim observations, 24-hour qualification and remaining
recovery/failure gates are separate outstanding work; adding Jev closes none of them.

## Research basis

Reviewed 2026-09-23. [TypeSafe's API](https://docs.typesafe.ai/api) documents typed
choices, complete distributions and usage. [Confidence](https://docs.typesafe.ai/confidence)
is derived from the distribution, not a calibrated probability of task correctness.
[Model specifications](https://docs.typesafe.ai/models) provide current limits and
pricing; verify your account before enabling. [Known limitations](https://docs.typesafe.ai/model-jaggedness/jev-1.13)
make adversarial and mixed-task evaluation necessary. Vendor latency statements
are not Pointsman measurements.
