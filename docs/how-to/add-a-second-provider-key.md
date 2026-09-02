# Add a second key to a provider, and rotate one

**What you get at the end:** a provider that spreads traffic across two of your API keys,
proof from the ledger of which key paid for each request, a live key rotated with a request in
flight, and the knowledge of what each refusal on this door means when you meet it.

Every command below was run against a live gateway while this page was written, against a
real vendor. One honesty note up front: the machine this was written on holds one DeepSeek
account, so the second key below points at the **same** environment variable as the first. The
gateway cannot tell, the mechanism is identical, and you will point yours at a second variable
holding a second key. Why a second provider row is the wrong way to do this is explained in
[provider credential pools](../explanation/provider-credential-pools.md#the-problem-and-the-workaround-that-breaks-the-router).

## What you need

A provider row of `adapter_type: openai_compatible` (see
[add a provider and a model](add-a-provider-and-a-model.md)). The three code-backed vendors,
OpenAI, Anthropic and Ollama, cannot hold a second key; the door refuses them by name, and the
reason is in the explanation page. The second key must reach the gateway process as an
environment variable: in compose that means exported and passed through in
`docker-compose.yml`, the same rule as the first.

```bash
A="$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD"
PID=$(curl -sf -u "$A" localhost:8080/admin/registry/providers \
  | jq -r '.[] | select(.name=="deepseek") | .id')
```

## Add the sibling

A sibling is a label, an `env:NAME` pointer, and nothing else required:

```bash
curl -sf -u "$A" -X POST localhost:8080/admin/registry/providers/$PID/credentials \
  -H 'Content-Type: application/json' \
  -d '{"label":"account-b","credential_ref":"env:DEEPSEEK_API_KEY"}' | jq
```

```json
{
  "id": "c8b2a32f-91e7-43ff-8f83-dad4c5fba736",
  "provider_id": "6a8fbf6d-097b-4719-b6f1-8f9d968cf941",
  "label": "account-b",
  "credential_ref": "env:DEEPSEEK_API_KEY",
  "credential_resolves": true,
  "enabled": true,
  "tpm_limit": null
}
```

`credential_resolves: true` means the variable is set on this instance. The value is never
returned, here or anywhere. The change takes effect without a restart: the registry reloads and
the pool is now two members, the primary from the provider row and this sibling. Keep the `id`;
it is how the ledger and the rotation door refer to this key, and it survives rotation, unlike
the label.

`GET` on the same path lists siblings only. The primary is not repeated here, because it is
already on the provider row and two copies of one fact is what this shape avoids.

## Prove both keys are serving

Send a few requests:

```bash
for i in 1 2 3 4; do
  curl -sf localhost:8080/v1/chat/completions \
    -H "Authorization: Bearer $YOUR_KEY" -H 'Content-Type: application/json' \
    -H 'X-Cache-Control: no-cache' \
    -d "{\"model\":\"deepseek-chat\",\"max_tokens\":8,\"messages\":[{\"role\":\"user\",\"content\":\"Say $i.\"}]}" \
    -o /dev/null -w '%{http_code} '
done
```

The responses will all say `X-Served-Provider: deepseek`, and nothing on a response names the
key. The ledger does. Its `provider_credential_id` column holds the sibling's id from above, or
the **provider row's** id for the primary:

```bash
docker exec pointsman-postgres-1 psql -U pointsman -d pointsman -c \
  "select created_at, model, provider_credential_id from usage_events
   where model='deepseek-chat' order by created_at desc limit 4"
```

```
 03:03:55 | deepseek-chat | c8b2a32f-91e7-43ff-8f83-dad4c5fba736
 03:03:54 | deepseek-chat | 6a8fbf6d-097b-4719-b6f1-8f9d968cf941
 03:03:53 | deepseek-chat | c8b2a32f-91e7-43ff-8f83-dad4c5fba736
 03:03:52 | deepseek-chat | 6a8fbf6d-097b-4719-b6f1-8f9d968cf941
```

Primary, sibling, primary, sibling: round-robin among live members, which is the selection rule
whenever no per-key ceiling is declared. SQL is the only place this is visible today; that gap is
on file.

The pool also shows on the metrics endpoint from the first pooled request on:

```bash
curl -s localhost:8080/actuator/prometheus | grep provider_credential
```

```
pointsman_provider_credential{deployment="deepseek:deepseek-chat"} 2.0
pointsman_provider_credential_live{deployment="deepseek:deepseek-chat"} 2.0
```

The first line is the configured total (its `_total` suffix is stripped by the exporter, which
is filed); the second is how many are enabled, resolving and not cooling right now.

## Rotate a key

Rotation replaces the variable behind an existing member and keeps its id. It is its own door,
not an edit, so that swapping a secret is one audited decision. This page rotated the sibling
onto a variable that is **not set**, which the door allows while the primary can carry the
traffic, because it is the shape of a rolling deployment and it demonstrates two things at once.

Start a long streamed request first, so something is in flight on the pool:

```bash
curl -sN localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $YOUR_KEY" -H 'Content-Type: application/json' \
  -H 'X-Cache-Control: no-cache' \
  -d '{"model":"deepseek-chat","stream":true,"max_tokens":300,
       "messages":[{"role":"user","content":"Write a 250-word story about a glacier."}]}' \
  > /tmp/stream.out &
sleep 2
```

Then rotate:

```bash
SID=c8b2a32f-91e7-43ff-8f83-dad4c5fba736
curl -sf -u "$A" -X POST localhost:8080/admin/registry/providers/$PID/credentials/$SID/rotate \
  -H 'Content-Type: application/json' \
  -d '{"credential_ref":"env:DEEPSEEK_API_KEY_ROTATED"}' | jq '{label, credential_ref, credential_resolves}'
```

```json
{"label": "account-b", "credential_ref": "env:DEEPSEEK_API_KEY_ROTATED", "credential_resolves": false}
```

**The stream in flight finishes on the old key.** Run here, the rotation landed two and a half
seconds into the stream; the gateway logged the client eviction a quarter of a second later, and
the stream completed two seconds after that with `data: [DONE]`, all 300 tokens, and a ledger
row attributed to this member's id. The client built from the old variable is closed gracefully
once its exchanges finish, not cut. Check yours the same way:

```bash
wait; tail -c 40 /tmp/stream.out
```

**The pool is now one live key of two.** The sibling is still a member, still enabled, and not
live, because its variable does not resolve. The first request routed after the rotation makes
the gateway say so, once, in its log:

```bash
docker logs --since 2m pointsman-gateway-1 2>&1 | grep provider-credential
```

```
WARN ... [provider-credential] deepseek:deepseek-chat is down to its LAST live key of 2 - the
next 429 takes this deployment out of routing entirely. Capacity, not quality: ...
```

and `pointsman_provider_credential_live` reads `1.0`. In a real rollout, set the new variable
on the instance and the member is live again on the next registry load; here, rotate back:

```bash
curl -sf -u "$A" -X POST localhost:8080/admin/registry/providers/$PID/credentials/$SID/rotate \
  -H 'Content-Type: application/json' -d '{"credential_ref":"env:DEEPSEEK_API_KEY"}' > /dev/null
```

The next routed request logs `recovered: 2 of 2 keys live again` at INFO, and the audit trail
holds both rotations with the variable names on each side:

```bash
curl -sf -u "$A" 'localhost:8080/admin/audit?limit=3' | jq '.[] | {action, detail}'
```

```
registry.provider_credential.rotate  {from_ref: "env:DEEPSEEK_API_KEY_ROTATED", to_ref: "env:DEEPSEEK_API_KEY", ...}
registry.provider_credential.rotate  {from_ref: "env:DEEPSEEK_API_KEY", to_ref: "env:DEEPSEEK_API_KEY_ROTATED", ...}
registry.provider_credential.create  {label: "account-b", provider: "deepseek", ...}
```

A rotation does not clear a cooldown the member is serving. If the key was rate-limited a
moment ago, it stays out for the rest of its window (five seconds by default), so a rotation
cannot be used to paper over a 429.

## Give a key its own ceiling

If one key is on a smaller plan than the other, declare its tokens-per-minute ceiling on the
member. This is an edit, not a rotation:

```bash
curl -sf -u "$A" -X PUT localhost:8080/admin/registry/providers/$PID/credentials/$SID \
  -H 'Content-Type: application/json' -d '{"label":"account-b","tpm_limit":120}' > /dev/null
```

The number is deliberately small so the effect shows inside one page. Eight requests of about
80 tokens each, one second apart, attributed by the same ledger query:

```
account-b   primary   account-b   primary   primary   primary   primary   primary
```

The sibling served two, reached 160 tokens in its minute against a usable ceiling of 108 (ninety
percent of 120), and received nothing more until the window passed; the primary, with no
ceiling, took everything else. The check estimates a request from its prompt length only, so a
member is chosen until its tally is within one prompt of the usable ceiling, not before. A
`PUT` without `tpm_limit` clears it. The primary's ceiling is `credential_tpm_limit` on the
provider row itself.

Two limits to keep apart: this one is per key and independent; the provider-total limit in
routing configuration is what the gateway sends to the vendor in aggregate, and the two are not
halves of each other.

## The refusals you will meet

Each of these was run. The messages say what to do.

- **`400`, "provider 'openai' is code-backed (openai) and cannot hold a pool"** - the three
  code-backed vendors are pools of one. Not a misconfiguration; a limitation with its reason in
  the message.
- **`409`, "that would leave enabled provider ... with no live outbound key ... disable the
  PROVIDER instead"** - on a delete, a disable, or a rotation onto an unset variable, when the
  member is the last live one. Disable the provider first if that is what you mean; then the
  same call goes through.
- **`400`, "credential_ref is not updatable here - POST /{id}/rotate replaces the secret"** -
  you sent a changed pointer to the edit door. Rotation has its own.
- **`400`, "credential_ref is already 'env:...' - a rotation to the same reference changes
  nothing"** - the audit log would otherwise claim a secret was replaced.
- **`400`, "'primary' is the label the composed primary always carries"** - pick another label.
- **`400`, "credential_ref must be an env reference (env:NAME) - secrets are never stored"** -
  you pasted the key itself. Put it in a variable and point at the variable.
- **`400`, "tpm_limit must be positive, or omitted for no declared ceiling"** - zero is not
  "no limit" here; omit the field.

## Remove a sibling

```bash
curl -sf -u "$A" -X DELETE localhost:8080/admin/registry/providers/$PID/credentials/$SID -w '%{http_code}\n'
```

`204`, provided another key stays live. Ledger rows that name the deleted member keep naming it;
the column is not a foreign key, on purpose.

## What a 429 on one key does now

You do not have to do anything for this part; it is what the pool is for. A 429 or a 402 from
the vendor cools the key that served, for as long as the provider asked (its `Retry-After`,
capped at five minutes) or for five seconds when it did not say, and the next requests go to
the other key. The request that met the 429 is not retried on the sibling; it takes the
fallback ladder as any rate-limited request always has, disclosed on `X-Model-Resolution`. The
provider's circuit breaker does not count it: a key that fails persistently keeps cooling on
the provider's own clock while its sibling serves, and only a genuine outage (5xx, timeouts)
opens the breaker. The run that showed the earlier breaker behaviour, and the fix, are in
[the explanation page](../explanation/provider-credential-pools.md#a-429-cools-the-key-not-the-provider);
the three ways traffic stops reaching a provider, told apart, are in
[gateway-controls.md](../gateway-controls.md#my-requests-stopped-reaching-a-provider---three-conditions-three-answers).
