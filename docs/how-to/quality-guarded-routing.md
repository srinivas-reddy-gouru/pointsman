# Route only to models with quality evidence (experimental, opt-in)

`quality-guarded` serves a cheaper model only where you have evidence it is good enough for the task.
It keeps three things apart: **quality** (labels from a validator or a reviewed gold set, never
latency, price, HTTP success or silence), **reliability** (the existing health, breaker and ladder
machinery), and **cost** (declared prices, used only to rank models that are already qualified).

**Status: source-complete and offline-verified only.** Unit, router and end-to-end tests on the
fast suite pass and the safety checks are mutation-proven; the full estate, live evaluation,
statistical qualification of any real model, enabled-mode endurance and release promotion are
**NOT RUN**. Treat it as experimental. Design and acceptance mapping:
[`docs/project/design/quality-guarded-routing.md`](../project/design/quality-guarded-routing.md).

## What it does on each request

1. The group's strategy reads the **active quality policy** from memory (refreshed in the
   background; selection never touches the database or calls a learner, judge or classifier).
2. It picks the request's **task profile**: the group's default, or - only when that profile
   says it trusts caller hints - the profile a valid `X-Task-Type` names. A hint can never select a
   profile that does not accept hints.
3. **Qualified now** = the profile's qualified models whose evidence has not expired and whose
   registry row still matches the row the evidence was bound to. An expired policy, or an
   organization outside the profile's scope, qualifies nothing.
4. Among the candidates that survived every existing filter (permissions, capability, health,
   budget) and are qualified now, it picks the **lowest declared price**; an undeclared price ranks
   last, never as free. Optional exploration (at most 20%, off by default) samples among qualified
   models only, from trusted label counts; unknown counts switch it off.
5. No qualified candidate survived: the **declared baseline**, then its declared fallbacks. None
   survived either: `503 quality_policy_unavailable`. Never a random or unqualified model.
6. Session affinity, family preference and **every fallback hop** are held to the same boundary;
   the group never escalates to a neighbouring group; the **response cache is bypassed**.
7. The response says what served it, and carries a signed receipt for later evidence.

| Response header | Meaning |
|---|---|
| `X-Quality-Route: qualified; profile=<id>; policy=<n>` | a qualified model served |
| `X-Quality-Route: baseline; profile=<id>; policy=<n>; reason=<r>` | the declared baseline served; `r` is `none_qualified`, `no_qualified_eligible`, `evidence_stale`, `policy_expired`, `profile_out_of_scope` or `fallback_to_baseline` |
| `X-Quality-Receipt: q1.<payload>.<signature>` | cite this when submitting evidence; binds organization, decision, served model, profile, policy and serving conditions |

A request with no policy loaded is refused with `503` and `code: quality_policy_unavailable`
(`reason` in the message: `policy_absent`, `no_profile` or `no_eligible_baseline`).

## Turn it on

```bash
POINTSMAN_QUALITY_ENABLED=true
```

and route a group to it in `routing.yml`:

```yaml
pointsman:
  routing:
    groups:
      support-extract:
        strategy: quality-guarded
        candidates:
          - { provider: openai, model: gpt-4o-mini }
          - { provider: openai, model: gpt-4o }
```

Until a policy is promoted the group refuses every request. Every other setting, with its unit, bound
and default, is in [the configuration reference](../reference/configuration.md) under *Optional
quality-guarded routing*.

## 1. Register a validator (organization administrator)

Only a registered key may submit trusted evidence, for its own organization and listed rubrics.

```bash
curl -u admin:pw -H 'Content-Type: application/json' \
  -X POST localhost:8080/admin/quality/orgs/$ORG/validators \
  -d '{"key_id":"'$VALIDATOR_KEY_ID'","name":"fields-checker","rubrics":["fields"]}'
```

## 2. Freeze an evaluation and adjudicate one sealed batch (operator)

The spec fixes everything the verdict depends on - profile, rubric, baseline, candidates, required
groups, `q_min`, `delta`, `severe_max`, confidence, method, design, the corpus hash, evidence lifetime,
scope and pipeline - BEFORE you look at results. There are no defaults; the numbers below are an
illustration, not a recommendation.

```json
{"schema":"pointsman.quality-eval-spec/v1","profile_id":"support-extract",
 "rubric":{"id":"fields","version":"3"},
 "baseline":{"model":"gpt-4o","model_version":"2024-08-06"},
 "candidates":[{"model":"gpt-4o-mini","model_version":"2024-07-18"}],
 "groups":["en","de"],"q_min":0.95,"delta":0.02,"severe_max":0.01,"confidence":0.95,
 "method":"clopper-pearson-bonferroni-v1","design":"independent",
 "corpus_sha256":"<64 hex>","evidence_ttl_days":90,"scope":{"orgs":[]},
 "pipeline":{"task_source":"group_default"},"illustrative":false}
```

`POST /admin/quality/epochs` registers it (the same spec twice returns the same epoch).
`POST /admin/quality/epochs/{id}/adjudicate` takes ONE batch of labelled rows - one row per task per
model, `outcome` `success`, `failure` or `missing` - and records the verdict forever.

How the verdict is reached: every bound the decision uses (per group, the candidate's success and
severe-error rates and the baseline's success rate) is an exact Clopper-Pearson interval at a
Bonferroni-allocated level, so they hold simultaneously at the spec's confidence. A candidate is
QUALIFIED only if, in **every** required group, its lower success bound is at least `q_min`, it is
within `delta` of the baseline's upper bound, and its severe-error upper bound is at most
`severe_max`. It is REJECTED when the evidence shows it fails; INSUFFICIENT when the evidence cannot
tell (an empty group is never a pass); INCOMPLETE when any selected row has no label. Duplicated
tasks, declared clusters and weighted or sequential designs are refused as UNSUPPORTED rather than
counted as independent. Price and speed are not inputs: a cheap model qualifies exactly when its
labels support it.

One adjudication per epoch. Changing a threshold is a new spec; a new spec on a corpus that was
already adjudicated is marked `respecified_after_look` and can never support promotion - the
repeated-look pattern a fixed-sample interval does not cover. Specs marked `illustrative` can never
promote either.

## 3. Preview, then promote a policy (operator)

```json
{"schema":"pointsman.quality-policy/v1","expires_at":"2026-12-31T00:00:00Z",
 "profiles":[{"id":"support-extract","group":"support-extract","default_for_group":true,
   "rubric":{"id":"fields","version":"3"},"baseline":"gpt-4o","baseline_fallbacks":[],
   "orgs":[],"hints":{"trust":"none","task_types":[]},
   "pipeline":{"task_source":"group_default"},"exploration":{"epsilon":0.0},
   "qualified":[{"model":"gpt-4o-mini","model_version":"2024-07-18","epoch_id":"<epoch>"}]}]}
```

`POST /admin/quality/policy/preview` shows every error, warning and the change against the active
version. The server - not the draft - binds each qualified entry: it checks the epoch (adjudicated,
not illustrative, not re-specified, same profile, rubric and pipeline, the candidate QUALIFIED,
evidence unexpired, scope compatible) and writes the registry digest, spec hash and evidence expiry
itself. A draft that asserts its own binding is refused.

`POST /admin/quality/policy/promote` with `{"document": ..., "expected_version": <active or null>,
"reason": "..."}` creates the next immutable version and reloads every instance through the
control-plane channel. `POST /admin/quality/policy/rollback` with `target_version` re-validates that
old document today: evidence that has expired since, or a registry row that has changed, refuses the
rollback unless you pass `"drop_expired": true`, which removes those entries. Rollback never revives
expired evidence. `GET /admin/quality/status` shows what every instance is actually enforcing.

## 4. Submit evidence

`POST /v1/quality/assessments` with an API key:

```json
{"receipt":"q1....","rubric_id":"fields","rubric_version":"3","outcome":"failure","severe":false,
 "source":"trusted_validator","external_id":"job-8812","revision":0,"lane":"audit",
 "inclusion_probability":0.05,"evidence_ref":"s3://audits/8812"}
```

- `source` is checked by the server: `trusted_validator`/`reviewed_gold` only from a registered
  validator key; any other key of the organization may send `voluntary`; another organization's
  receipt does not verify.
- One identity (`source`, validator, `external_id`) and `revision` is stored once; the same payload
  again is a duplicate (`200`), a different payload is `409`; a correction is a higher revision.
- No weights, counts or scores are accepted, and no payload: `evidence_ref` is an opaque reference.
- Trusted, judge-proxy and voluntary evidence are kept in separate namespaces and never mixed;
  voluntary ratings are self-selected and never used for qualification. Stored evidence supports
  qualification only through a sealed batch; this call does not change routing.

## What it does not promise

- No evidence means baseline routing and "quality unknown", not a cheaper model.
- Qualification covers the recorded task distribution, rubric, model versions and pipeline. It is
  not a per-answer guarantee and does not transfer to a new model version, rubric or classifier.
- A judge's score is a proxy until a separate calibration says otherwise; prompt-injection
  mitigations reduce, not remove, the risk of a manipulated score.
- A DEGRADE limit rule re-enters resolution with its substitute model: the quality boundary then
  applies only if the substitute is itself a quality-guarded group. Existing budget controls prevail.
