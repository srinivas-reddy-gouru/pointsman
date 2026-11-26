# Work out what happened to a request

**What you get at the end:** for any request a caller complains about, the model that answered, the
provider it went to, what it cost, how long it took, and whether it was refused - without guessing.

Use request identifiers to correlate response headers, both replicas' logs and ledger records. Set `POINTSMAN_PROJECT` to your installation name and `POINTSMAN_COMPOSE` to the active rendered file (for example, `multi-instance-private/compose.json`). The rendered service `gateway` is the proxy, not the Java gateway. The values below are examples.

## Start from the request id

Gateway request responses carry a correlation ID. Keep it alongside the replica and timestamp; proxy-generated failures and unrelated background logs may have no gateway request ID:

```
X-Request-ID: req-82792eaf
```

### Collect request correlation

Ask the complaining caller for this first. Without it you are searching by timestamp, and
timestamps do not distinguish between two users with the same problem.

```bash
# From the bundle directory, using the active rendering and original project name.
docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" \
  logs --since 30m gateway-a gateway-b 2>&1 | grep -F "req-82792eaf"
```

For one request that gives you the whole story in order:

```
audit - event=llm_request  model=chat-tier  messages=1  streaming=false
ChatCompletionsController - sync request model=chat-tier
strategy=weighted-random chose openai:gpt-4o-mini (decisionId=5924a680-...)
OpenAiProvider - sync call model=gpt-4o-mini messages=1
audit - event=llm_response  model=chat-tier  latency_ms=773  tokens_prompt=11  tokens_completion=5
```

### Read the decision path

Read it as a sequence of decisions. What was asked for, what the router chose and why, which
provider was actually called, and what came back. A missing line is a reason to investigate log level, coverage and the selected path; it does not prove that no provider work occurred. Dispatch records distinguish known sends, observations and uncertainty.

## If you have no request id

The gateway keeps a queryable record. It needs an organisation:

```bash
curl --fail-with-body -sS -u "$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD" \
  "http://localhost:8080/admin/observe/requests?org=$ORG&page=0&size=20" | jq .
```

The response holds rows under `items`, with `page`, `size`, `total_items` and `total_pages`. Each row carries `model`, `provider`, `status`, `latency_ms`, `cost_usd`, `cache_hit`,
`error_type`, `total_tokens` and `trace_id`. For server-side filtering use supported `from`, `to`, `model`, `cache_hit` and `outcome` parameters. Sorting by latency or inspecting `error_type` is a client-side operation on the returned rows, not an undocumented query parameter.

### Distinguish a query error from an upstream failure

Omitting required `org` returns `400 invalid_request_error` in v1. The earlier misleading 502 behavior was fixed. Supply the organization UUID and use `page`/`size` for pagination; `limit` is not this endpoint's page-size parameter. Authentication failures are separate 401/403 responses.

## Reading the headers instead

For a request you can reproduce, the response headers answer most questions without any log at all:

- **Was it cached?** `X-Cache: HIT-L1` means the in-process exact-match tier answered, `HIT-L2` the
  shared semantic one, `MISS` neither. A cache hit has no `X-Served-Provider`, because nobody was
  called - which is also why it was fast.
- **Did it go where you expected?** `X-Provider-Model` is the identifier the provider reported.
  `X-Requested-Model` is what the caller asked for. When they differ, `X-Resolved-Model` says why,
  in words: `gpt-4o-mini (normalized from "GPT-4O-MINI")`.
- **Did it fall back?** `X-Attempted-Models` lists every model tried, in order. Its absence means
  the first choice answered.
- **Was it rate limited?** `X-RateLimit-Remaining-Requests` counts down. Unknown or unlimited headroom and warn-only rules are omitted; this is not a remaining-money header.

The full list, with the condition each one appears under:
[response headers](../reference/response-headers.md).

## Is it the gateway or the provider?

```bash
curl -s localhost:8080/actuator/health
```

The components to read are `db`, `counterStore` and `policyService`. There is no `redis`
component: the Redis auto-configuration and its indicator are excluded, and `counterStore` is the
checked health of the Redis-backed counters. In the v1 profile, `POINTSMAN_BUDGET_FAILURE_MODE=deny`: when an enforcing spend cap cannot be verified, new work is refused with `503 budget_unverifiable`. A lost-trust fence returns `budget_recovering` until its recovery requirements are met. Rate-only checks and requests without an enforcing spend cap have different behavior; a degraded aggregate health response does not imply unrestricted spending.

When the learner is unavailable, parameter polling and reward delivery can fail while routing continues from local state or the strategy's documented fallback. Inspect `GET /admin/bandit/state` and each replica's metrics. Do not interpret a health label as proof that a specific decision used a static strategy.

## Slow requests

`latency_ms` is an end-to-end gateway request measurement, not an isolated measure of gateway overhead. Compare like workloads and inspect queueing, tokenizer admission, semantic embedding/Redis time, durable journal I/O, provider response time and streaming duration. The [published performance scope](../performance.md) is not a rule that every multi-second request must be the provider.

Correlate the same request across replica, proxy and provider evidence before changing routing or increasing a timeout. A synthetic recorder, storage pressure or local admission can also delay a response.

If it is genuinely the gateway, the first thing to check is whether the semantic cache is doing an
embedding on the request path for prompts too short to benefit - `X-Cache-Semantic: skipped-short`
tells you it correctly did not.
