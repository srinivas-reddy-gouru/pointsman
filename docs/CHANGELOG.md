# Changelog

Client-visible behavior changes to the OpenAI-compatible surface (`/v1/*`). Internal refactors,
tests, and infra are tracked in git history / the release tags, not here — this file is for changes
a **caller** would notice. Newest first.

## Unreleased — A stored rule naming `endpoint` now enforces

Behaviour change on existing data, announced rather than discovered. Limit rules have always been
able to name `endpoint` in `applies_when` or `count_by`: the rules API accepted it and stored it,
and it never fired, because a request did not carry which endpoint served it. It does now, so any
rule already stored naming `endpoint` is live from this version - it was inert, and it enforces.
Nothing in the shipped seed, the migrations or the sample configuration names it, so this affects
only a rule an operator wrote by hand. The legal values are `chat.completions` and `embeddings`;
a stored value naming an endpoint this gateway does not serve stays inert (it can never match a
request) and is refused the next time that rule is written.

An embeddings model row may now also declare no `fallback_model` and may not join a route set
that names a different model. Both are refused at the registry write and import doors, and
neither can be reached by the router: an embeddings request falls between deployments of the
resolved model and never to another model.

## Unreleased — The model kind (embeddings rows)

Additive. `GET /v1/models` and `GET /v1/models/{id}` gain `features`: the capability claims the
registry parsed for the row (lowercase, sorted, e.g. `["json_mode","tools"]`; omitted when the row
claims none). A model row may now declare `capabilities: {"features": ["embeddings"]}`, and the
claim is exclusive both ways - such a row never serves a chat request, and an embeddings request
(no endpoint yet) resolves only to such rows. A chat request naming an embeddings model gets the
existing `no_capable_model_allowed` 400 with `X-Missing-Capability: chat`; the reverse names
`embeddings`. The admin door refuses `embeddings` beside any chat capability.

## Unreleased — Observability O-5 (golden signals + exemplars — note for dashboard/scrape authors)

No API change, no behavior change. New golden metrics (all bounded labels — no per-tenant/key/request
labels; per-tenant cost stays on spans): `gateway.request.cost.usd{model,provider}` ($ spend),
`gateway.cache.cost_saved.usd{model}` (avoided spend), `gateway.stream.ttft` (streaming first-token
histogram), `gateway.fallback.rung_depth` (fallback depth distribution). RED latency is now a histogram
(`http.server.requests` + `gateway.stream.ttft` via `percentiles-histogram`) — the exemplar attachment
points. **Scrape note:** exemplars (the metric→trace `trace_id` link) render ONLY in the OpenMetrics
format — scrape with `Accept: application/openmetrics-text`. Reused, NOT duplicated: HTTP rate/errors
(`http.server.requests`), token usage (`gen_ai.client.token.usage`), provider duration
(`gen_ai.client.operation`).

## Unreleased — Observability O-4 (evaluation plane — note for dashboard/query authors)

No API change, no behavior change (representation only). One TRACE attribute rename (update saved trace
queries): the bandit reward on the `bandit.reward` span, `pointsman.reward` → `gen_ai.evaluation.score.value`
(+ `gen_ai.evaluation.name = "bandit_reward"`) — the [0,1] outcome-quality score, now a SemConv GenAI
evaluation signal. Added (additive): a `gen_ai.evaluation.result` event on the `guardrail.input`/
`guardrail.output` span for every non-trivial guardrail outcome (`score.label` ∈
blocked/redacted/flagged/skipped, `gen_ai.evaluation.name` = the rule) — a blocked request is now
legible in the trace with its reason. The `gen_ai.evaluation.*` conventions are OTel **Development**
status. Clean passes emit no event (rates live on the existing `gateway.guardrail.evaluations` counter).

## Unreleased — Observability O-2 (SemConv naming — note for dashboard/query authors)

No API change. Three TRACE attribute names changed (observability-internal; update any saved trace
queries): `gen_ai.response.time_to_first_chunk` → `gen_ai.server.time_to_first_token` (the SemConv
v1.37 name); `gen_ai.request.stream` → `pointsman.request.stream` (SemConv has no such attribute — no
invented gen_ai.\* names); `pointsman.resolved_model` → `pointsman.model.resolved` (duplicate collapsed onto the
established name). Added: `gen_ai.provider.name` on the per-attempt span.

## Unreleased — Observability O-1 (trace legibility + the correlation contract)

### Added — `X-Trace-Id` response header (§10a correlation contract)

- Every served `/v1/*` response now carries **`X-Trace-Id`** (the 32-hex W3C trace id) alongside the
  existing `X-Request-ID` echo — a support ticket can quote either id and the operator can find the
  request by both (the root span carries `pointsman.request.id`; the usage ledger already stores
  `trace_id`). With tracing disabled the header is **absent** — never a fabricated correlation.

## Unreleased — Hardening 2b (TIME axis)

### Changed — mid-stream idle timeout on streaming responses (NG-1)

- A streaming response that goes **silent for longer than `pointsman.streaming.stream-idle-timeout-ms`
  (default 45s) after its first chunk** is now terminated with an in-band SSE error event
  (`provider_timeout`), instead of being held open until the coarse 5-minute total SSE timeout.
  The idle window **resets on every chunk**, so normal inter-chunk pacing is unaffected — only a
  genuine mid-stream stall trips it. Set to `0` to disable.
- Pre-first-byte behavior is **unchanged**: a stream that never produces a first chunk is still the
  fallback ladder's concern (`pointsman.fallback.stream-first-chunk-timeout-ms`), and a committed stream
  is never re-routed to another model after its first chunk.

## Unreleased — Pipeline slice ② (S9 fallback ladder + S10 transparency contract)

### Added — caller routing directives and `service_tier` passthrough

- **`X-Route-Mode: availability | consistency`** — availability (default) lets a FAILED model
  fall back cross-model within the key's allowed set; `consistency` restricts fallback to other
  deployments of the exact named model (exhaustion → 503 `model_unavailable`). NOTE: distinct
  from the pre-existing `X-Routing-Mode` header (smart-routing tier override) — one character
  apart; they are parsed independently.
- **`X-Route-Preference: fastest | cheapest | balanced`** — a soft ORDERING over candidates
  within the allowed set (never excludes, never widens). Unknown values are **400**
  (`invalid_route_preference` / `invalid_route_mode`) — closed enums fail loudly.
- **`service_tier`** (OpenAI body param) — accepted and forwarded ONLY to models whose registry
  record claims the `service_tiers` feature; never a routing input. The response's
  `service_tier` field reports the provider-served tier (currently always `null`/omitted:
  Spring AI's response metadata does not expose it — honest "unsupported" until the wire-capture
  quirk lands).
- Per-key defaults for both directives: `fallback_mode` / `route_preference` on the key
  (`PUT /admin/keys/{id}/policy`).

### Added — new response headers (closed set, REQ-S10-01)

- `X-Attempted-Models` — on any multi-attempt response AND the exhaustion 503.
- `X-Served-Provider` — the provider that actually served.
- `X-Model-Resolution` gains the fallback vocabulary:
  `fallback(<from> -> <served>, rung <n>, <error-type>)`.
- **RFC deprecation signaling**: any response served BY a DEPRECATED model carries
  `Deprecation: @<unix-ts>` (RFC 9745), `Sunset: <http-date>` (RFC 8594), and
  `Link: </v1/models/{successor}>; rel="successor-version"` when a successor edge exists.

### Changed — exhaustion is now a structured 503 (BREAKING for clients matching the old shape)

When every eligible model fails, the response is **503** with `error.type =
"service_unavailable"`, `error.code = "all_allowed_models_unavailable"` (or
`"model_unavailable"` in consistency mode), a `Retry-After` header, `X-Attempted-Models`, and
`error.details.attempted_models`. Previously this surfaced as the LAST candidate's error
(e.g. a bare 429/502) or a generic 502 "All routing candidates exhausted".

### Changed — mid-stream failure contract (documented)

Fallback is **pre-first-byte only**. A stream that fails before any chunk (including a
first-chunk stall beyond `pointsman.fallback.stream-first-chunk-timeout-ms`, default 10s) falls back
transparently. After the first chunk, the model never changes: a failure terminates the stream
with an in-band OpenAI-shaped error event (`data: {"error": {...}}`) followed by stream end —
clients must handle the error event, not expect an HTTP error status.

### Added — `error.details` object (additive)

Pipeline 4xx/5xx bodies may now carry `error.details` with coarse fields
(`attempted_models`, `missing_capability`, `allowed_models`). The existing
`message/type/param/code` fields are unchanged.

## Unreleased — Pipeline Spine ① (request pipeline: A\*/E(r), lifecycle, resolution, two gates)

### Changed — blank / unresolvable model now serves instead of 400 (BREAKING for clients relying on the 400)

A request with a **blank** `model` (or an unresolvable garbage name, under the default
`pointsman.resolution.unknown-model: fallback-to-allowed`) previously returned **400**. It now
**resolves within the key's effective allowed set** and serves: key default → semantic → tier →
cheapest-eligible, and only returns 4xx when the allowed-and-capable set is genuinely empty. A
client that treated blank-model 400 as a validation signal will now get a 200 completion instead.
The served model is disclosed via the `X-Model-Resolution` / `X-Resolved-Model` response headers.

- Rationale: availability by removing a special case (the LiteLLM #9663 gap). See
  [`request-pipeline-design.md`](project/design/request-pipeline-design.md) §BLANK/UNRESOLVABLE and REQ-S3-06/07.
- Opt back into strict behavior per-key or globally: `pointsman.resolution.unknown-model: resolve-only`
  (ladder runs, unresolvable ⇒ 400) or `reject` (only exact ids accepted).
- Unchanged: a request naming a model **outside** the key's allow-set is still **403**
  `model_not_allowed` (never laundered into a serve); an image request with no vision-capable
  allowed model is still **400** `no_capable_model_allowed`.
