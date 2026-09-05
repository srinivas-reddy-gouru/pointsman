# Add a provider and a model

**What you get at the end:** a new vendor your keys can route to, added with four HTTP calls and
no restart, and a paper trail that proves it worked before any real traffic touched it.

Every command below was run against a live gateway while this page was written.

## First, the shape of the thing

**A provider is a database row, not a code change.** Anything that speaks the OpenAI chat
completions dialect - DeepSeek, Grok, Groq, Moonshot, a vLLM box in your rack - is
`adapter_type: openai_compatible` plus a base URL. The differences between vendors that matter
(and there are real ones) are declared as `quirks` on the row rather than patched into code.

A **model** is a second row that binds a model id to a provider and carries its prices. The
gateway cannot compute spend for a model it has no prices for, so the prices go in at creation
rather than being an optional extra you add when billing surprises you.

The safe order, and the one this page follows: **create the provider disabled, bind the model,
probe, then enable.** A disabled provider takes no traffic, so everything up to the last step is
consequence-free.

## Log in

The registry door accepts HTTP Basic with the admin credentials the gateway was started with -
no cookie dance needed for scripts:

```bash
A="$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD"
```

## Create the provider, disabled

```bash
PID=$(curl -sf -X POST localhost:8080/admin/registry/providers -u "$A" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "deepseek",
    "adapter_type": "openai_compatible",
    "base_url": "https://api.deepseek.com",
    "credential_ref": "env:DEEPSEEK_API_KEY",
    "quirks": {"reasoningField": "reasoning_content"},
    "timeout_ms": 60000,
    "enabled": false
  }' | jq -r .id)
```

**The API key is not in that payload.** `credential_ref` names an environment variable on the
gateway process; the secret itself never travels through the API and never lands in the database.
The response tells you immediately whether the reference resolves:

```json
"credential_ref": "env:DEEPSEEK_API_KEY", "credential_resolves": true
```

`credential_resolves: false` means the variable is not set where the gateway runs - fix that
before probing, because a probe without a credential tests nothing you care about.

## About those quirks

Vendors advertise OpenAI compatibility and then differ in ways that silently corrupt your
numbers. The quirks map is where the differences are declared, per provider, and these three are
the ones the launch vendors actually needed:

- `"reasoningField": "reasoning_content"` - DeepSeek's reasoner puts its chain of thought in a
  field the OpenAI dialect does not have. The gateway drops it by default and forwards it only
  when the caller asks with `X-Include-Reasoning: true`.
- `"reasoningTokens": "excluded_from_completion"` - Grok reports reasoning tokens only in
  `total_tokens`, not in `completion_tokens`. Measured live while onboarding it: 194 prompt, 1
  completion, 334 total. Without this quirk the missing 139 tokens are billed by the vendor and
  invisible to your budget - a 41 percent cost undercount on that request.
- `"streamUsage": "stream_options"` - several vendors (like OpenAI itself) send token counts on a
  stream only when `stream_options` asks for them. Without this quirk every streamed response
  ledgers zero tokens and zero spend, which looks like a discount and is an accounting hole.

An unknown quirk key or value fails loudly: the admin door refuses the write with a 400, and a
row that carries one anyway fails when its client is built, so the provider shows unavailable.
A valid but wrong quirk does not fail at all. It produces plausible wrong numbers, which is worse - so copy
the vendor's entry from `scripts/onboard-providers.sh` when it is one of the launch four rather
than deriving it fresh.

## Bind a model, with its prices

```bash
curl -sf -X POST localhost:8080/admin/registry/models -u "$A" \
  -H 'Content-Type: application/json' \
  -d '{
    "provider_name": "deepseek",
    "model_id": "deepseek-chat",
    "input_per1k": 0.00027,
    "output_per1k": 0.0011,
    "enabled": true
  }'
```

Prices are dollars per thousand tokens. The model row is also where a context window, aliases,
capabilities (tool calling, vision, or the embeddings kind below) and a fallback model live -
all optional at creation, all editable later.

### A vector model is a row with one claim

An embeddings model is declared with `features: ["embeddings"]`, and that claim is exclusive:
an embeddings request resolves only to rows that carry it, and a chat request never resolves
to one, so a chat caller cannot be answered with a vector. The door refuses the claim beside
any chat capability (tools, json mode, a streaming claim, a non-text modality). The row's
output price is an explicit zero - an embeddings call has no completion tokens, and the door
requires both rates to be stated while budgets are on. Nothing serves embeddings yet; this is
the fact the endpoint will read.

```bash
curl -sf -X POST localhost:8080/admin/registry/models -u "$A" \
  -H 'Content-Type: application/json' \
  -d '{
    "provider_name": "openai",
    "model_id": "text-embedding-3-small",
    "input_per1k": 0.00002,
    "output_per1k": 0,
    "context_window": 8191,
    "capabilities": { "features": ["embeddings"] },
    "enabled": true
  }'
```

## Probe before you enable

```bash
curl -sf -X POST "localhost:8080/admin/registry/providers/$PID/probe" -u "$A"
```

The probe sends a one-token request through the real adapter with the real credential and
records the verdict on the row:

```json
"probe_status": "ok", "probe_at": "2026-08-31T22:13:39Z"
```

**The probe is advisory, not a gate.** If it fails and you know better - the vendor is briefly
down, or the probe model is not one you bound - you can enable anyway; enabling is just the PUT
below. But a failed probe on a fresh row is almost always the base URL or the credential, and
finding that out now costs one curl instead of a stretch of failing production traffic.

## Enable it

`PUT` replaces the row, so send the full payload with `enabled` flipped. A partial body is
refused rather than merged - `{"enabled": false}` alone comes back
`400: openai_compatible providers need a base_url` - which is deliberate: a merge that quietly
kept old values would make it impossible to tell what a row contains from the request that last
wrote it.

```bash
curl -sf -X PUT "localhost:8080/admin/registry/providers/$PID" -u "$A" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "deepseek",
    "adapter_type": "openai_compatible",
    "base_url": "https://api.deepseek.com",
    "credential_ref": "env:DEEPSEEK_API_KEY",
    "quirks": {"reasoningField": "reasoning_content"},
    "timeout_ms": 60000,
    "enabled": true
  }'
```

No restart. When this page was written, a request routed through the new provider two seconds
after the PUT returned.

## Prove a request actually lands there

```bash
curl -si localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $YOUR_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"deepseek-chat","messages":[{"role":"user","content":"hello"}]}' | head -12
```

Two headers on the response answer different questions, and the difference matters:

```
X-Served-Provider: deepseek
X-Provider-Model: deepseek-chat
```

`X-Served-Provider` is the gateway's own record of which provider row served the request - this
is the one that proves your new row took the traffic. `X-Provider-Model` is whatever identifier
the *vendor* reported back, which may be a dated snapshot name or an internal alias that differs
from what you asked for. When the two look inconsistent, the vendor's report is the honest one
about what ran; the gateway forwards it rather than papering over it.

## When it goes wrong

- **`credential_resolves: false`** - the environment variable is not set on the gateway process.
  In compose, that means the variable must be exported *and* passed through in
  `docker-compose.yml`; a variable set only in your shell does not reach the container.
- **Probe fails with a 401/403** - the key is set but wrong, or the vendor wants it in a header
  this adapter does not send by default. `extra_headers` on the provider row exists for the
  latter; values that look like credentials are refused there, deliberately - the credential
  belongs in `credential_ref`.
- **Probe fails with a 404** - almost always the base URL. `openai_compatible` appends the
  standard paths (`/v1/chat/completions`), so the base is the vendor's API root without them:
  `https://api.deepseek.com`, not `https://api.deepseek.com/v1/chat/completions`. Vendors differ
  on whether `/v1` belongs in the base (Groq wants `https://api.groq.com/openai`); the vendor's
  own curl example is the reference.
- **Enabled, but traffic goes somewhere else** - a request for a model the registry does not
  know is *not* refused. It falls into the cost tier and a cheap default answers, disclosed on
  the response rather than hidden. Asking for `no-such-model` while writing this page returned
  200 with:

  ```
  X-Model-Resolution: fallback (unresolvable "no-such-model")
  X-Resolved-Model: gpt-4o-mini (smart:cost)
  ```

  So if your new model's name has a typo in your client, you get answers - from the wrong
  model, at whatever the default costs. `X-Served-Provider` on the first few responses is the
  check that costs nothing; a missing or disabled model row, or a `provider_name` that does not
  exactly match the provider's `name`, all land in this same disclosed-fallback state.

## Turning it off again

Disable is the same PUT with `enabled: false`. Nothing is deleted and the probe history stays
on the row - but note what happens to in-flight demand: requests for its models do not start
failing, they take the fallback ladder to another provider, disclosed on the response. Run
immediately after disabling the provider this page was written against:

```
X-Served-Provider: openai
X-Model-Resolution: fallback(demo-model -> gpt-4o-mini, rung 3, upstream_error)
```

That is the designed behaviour - availability over refusal - but it means disabling a provider
moves its spend to whatever the ladder lands on rather than stopping it. Disabling the model
rows does not stop it either; the name just becomes unresolvable, and an unresolvable name is
answered by the cost tier's default, disclosed the same way. Both were run while writing this.

**The registry cannot make a name refuse.** If you mean *this key must not generate this
traffic at all*, that is admission control, not registry state: restrict the key's allowed
models, or put a limit rule in front of it. The registry decides where traffic goes; the
control plane decides whether it goes.

Full wire shapes and every refusal for these doors: [the admin API reference](../reference/admin-api.md).
