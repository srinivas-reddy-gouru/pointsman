# Changelog

Client-visible behavior changes to the OpenAI-compatible surface (`/v1/*`). Internal refactors,
tests, and infra are tracked in git history / the release tags, not here — this file is for changes
a **caller** would notice. Newest first.

## Unreleased — Pipeline Spine ① (request pipeline: A\*/E(r), lifecycle, resolution, two gates)

### Changed — blank / unresolvable model now serves instead of 400 (BREAKING for clients relying on the 400)

A request with a **blank** `model` (or an unresolvable garbage name, under the default
`illg.resolution.unknown-model: fallback-to-allowed`) previously returned **400**. It now
**resolves within the key's effective allowed set** and serves: key default → semantic → tier →
cheapest-eligible, and only returns 4xx when the allowed-and-capable set is genuinely empty. A
client that treated blank-model 400 as a validation signal will now get a 200 completion instead.
The served model is disclosed via the `X-Model-Resolution` / `X-Resolved-Model` response headers.

- Rationale: availability by removing a special case (the LiteLLM #9663 gap). See
  [`request-pipeline-design.md`](request-pipeline-design.md) §BLANK/UNRESOLVABLE and REQ-S3-06/07.
- Opt back into strict behavior per-key or globally: `illg.resolution.unknown-model: resolve-only`
  (ladder runs, unresolvable ⇒ 400) or `reject` (only exact ids accepted).
- Unchanged: a request naming a model **outside** the key's allow-set is still **403**
  `model_not_allowed` (never laundered into a serve); an image request with no vision-capable
  allowed model is still **400** `no_capable_model_allowed`.
