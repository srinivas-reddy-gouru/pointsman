# Issue a key and give it a budget

**What you get at the end:** a key a team can put in their `OPENAI_API_KEY` slot, with an enforcing monthly gateway-accounting budget. This is not a provider-invoice hard cap; interrupted usage can be estimated.

The examples create an organization budget and a virtual key. Replace the example names and caps with your intended policy.

## First, the shape of the thing

**An organisation holds the money; a key spends it.** You do not put a budget on a key and hope
every key gets one. You put it on the organisation, and every key underneath it draws from the same
pot. That is why one team overspending shows up as one bill rather than a hunt through twelve keys.

A key can carry its own smaller cap as well, which is how you hand a contractor a key that cannot
spend more than fifty dollars of your organisation's budget. The organisation's cap still applies
above it; the tighter of the two wins.

## Log in

For scripts against the release proxy, use HTTP Basic without a session cookie. Set your real admin environment values first, and use HTTPS for a remote deployment. Browser sessions still need CSRF and replica affinity; see [admin authentication](../reference/admin-api.md#authentication-once).

```bash
set -o pipefail
A="$POINTSMAN_ADMIN_USERNAME:$POINTSMAN_ADMIN_PASSWORD"
```

Stop after any failed request. Do not reuse an empty or `null` ID from an earlier error response.

## Create the organisation

```bash
ORG=$(curl --fail-with-body -sS -u "$A" \
  -X POST localhost:8080/admin/organizations \
  -H 'Content-Type: application/json' \
  -d '{"name":"acme"}' | jq -er .id)
```

## Give it a monthly budget

A budget is a limit rule that counts money over a calendar window. Twenty-five dollars a month,
resetting at midnight UTC on the first:

```bash
curl --fail-with-body -sS -u "$A" \
  -X POST "localhost:8080/admin/organizations/$ORG/rules" \
  -H 'Content-Type: application/json' \
  -d '{"amount":"cost","budget":25,
       "window":{"kind":"calendar","count":1,"unit":"month",
                 "anchor_zone":"UTC","anchor_reset_time":"00:00","anchor_day":1},
       "action":"block"}'
```

### Choose an enforcement action

 `block` refuses the request when the cap is reached. If you
would rather be told than stopped, `warn` counts and logs without ever refusing, which is the
honest way to find out what a team actually spends before you cap them. `degrade` attempts a permitted cheaper alternative when its prerequisites and budget checks allow one; it can still refuse. A lower price does not establish lower or higher answer quality.

## Issue the key

Replace `gpt-4o-mini` below with your enabled, tokenizer-configured model. An absent or empty `allowed_models` list means all models; this example deliberately restricts the key.

```bash
MINT=$(curl --fail-with-body -sS -u "$A" \
  -X POST "localhost:8080/admin/organizations/$ORG/keys" \
  -H 'Content-Type: application/json' \
  -d '{"label":"acme-prod","kind":"service","allowed_models":["gpt-4o-mini"]}')
KEY_ID=$(printf '%s' "$MINT" | jq -er .id)
export POINTSMAN_KEY=$(printf '%s' "$MINT" | jq -er .key)
```

### Choose key ownership

`kind` is required and the choice matters. A `service` key belongs to the organisation and
keeps working when the person who created it leaves. A `personal` key is bounded by its creator's
account and is refused when authentication observes that account is disabled. Cached metadata and revocation propagation have the [documented boundaries](../design/authentication.md); this is not an instant fleet-wide invalidation claim. Omit it and the request is refused with a
message explaining exactly this, which is deliberate: a key that outlives its owner by accident is
a security problem, and a key that dies with a departure by surprise is an outage.

The response contains the key **once**. The commands keep it in a shell variable rather than printing it; store it in your secret manager before ending the session. An illustrative response looks like:

```json
{ "id": "...", "key": "pointsman_test_77658dca...", "key_prefix": "pointsman_test_77658dca",
  "budget_usd": null, "rate_limit_rpm": null, "scope_id": "..." }
```

### Understand inherited budgets

`budget_usd: null` does not mean unlimited. It means this key has no cap of its own, and draws
on the organisation's. The prefix is what you will see in logs and on the dashboard; the full key
is shown only here, because only a hash of it is stored.

## Use it

```bash
curl -s localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $POINTSMAN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"hello"}]}'
```

## Check that the budget is really enforced

Read back the authored cost rule and the effective identity limits:

```bash
curl --fail-with-body -sS -u "$A" "http://localhost:8080/admin/organizations/$ORG/rules" | jq .
curl --fail-with-body -sS -u "$A" "http://localhost:8080/admin/organizations/$ORG/effective-limits" | jq .
```

The two reads answer different questions: windowed rules versus identity limit rows. Retain the returned rule ID and inspect request records and accounting evidence in a controlled mock-provider cap test. Confirm the expected refusal and no provider dispatch for the refused request.

`X-RateLimit-Remaining-Requests` and `X-RateLimit-Remaining-Tokens` describe request/token gating counters, **not remaining money**. They omit unknown or unlimited values and do not report warn-only rules. Their absence cannot establish whether a cost rule applies; v1 has no corresponding general remaining-budget header.

## What happens if Redis goes down

Rate-limit checks can fail open when the counter store is unreachable. Spend-cap admission depends on `pointsman.budget.failure-mode`:

| Mode | Enforcing spend cap applies | No enforcing spend cap |
|---|---|---|
| `deny` (default) | Refuse `503 budget_unverifiable`; do not query the ledger | Continue without counter-store enforcement |
| `allow` (opt-in) | Check readable caps against committed ledger spend; skip and count caps the ledger cannot answer | Continue |

The ledger records the identity chain. Rules counted by authored tree scopes, platform ceilings, models or sessions cannot be reconstructed from that chain; each unanswerable read increments `pointsman.budget.oracle.unanswerable`. In `allow` mode, concurrent ledger reads are bounded by `POINTSMAN_BUDGET_LEDGER_FALLBACK_MAX_CONCURRENT`.

Ledger estimates do not provide atomic reservations, so `allow` can overspend. Neither mode bypasses a lost-trust fence. See [counter-store failure behavior](../gateway-controls.md#when-redis-is-down).

## What happens if Redis restarts or loses data

After any Redis
restart, failover, reload or data loss, a request governed by a blocking, degrading or throttling cost rule gets a 503
with the code `budget_recovering`. That happens under both failure modes, until the balance is re-established. A
clean restart that lost nothing refuses too, because nothing yet proves what it kept. Rate limits, warn-only budgets
and keys with no budget are unaffected.

To reopen a tenant's budgets, review retained counters, journal evidence and provider usage, including any database-backup gap. A ledger total or backup-time counter snapshot alone may be incomplete. Follow the [budget-trust recovery procedure](../operating-notes.md#recovering-budget-trust-after-counter-store-loss) before attesting:

```bash
curl --fail-with-body -sS -u "$A" http://localhost:8080/admin/budget/trust | jq .
```

This read does not reopen spending. Follow the linked recovery procedure to review each tag's generation, evidence and `attestationFloor` before constructing an attestation. Do not copy a sample balance into a live recovery write. The declared balances must cover retained spend and unresolved obligations; an arbitrary number can reopen an underfunded budget. Some startup generation initialization is transient, whereas a lost-trust fence needs operator recovery—bounded retries do not remove that fence.



See [multi-instance.md](../multi-instance.md) for the full failure posture.

Full wire shapes for every door this guide touches: [the admin API reference](../reference/admin-api.md).
