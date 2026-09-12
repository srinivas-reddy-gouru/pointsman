# Tutorial: from nothing to a routed request

**Where you will be at the end:** a gateway running on your machine, a key you minted yourself,
a request served through it, a cached repeat served for free, and a traffic split you defined -
with the gateway telling you, in headers, exactly what it did at every step.

This page is a guided walk, not a reference: do the steps in order, and each one shows what you
should see before you move on. If you already know what you want and just need the commands,
the [how-to guides](../how-to/) are shorter. Expect the whole walk to take about fifteen
minutes, most of it waiting for the first boot.

You need **Docker** and **one provider API key** (the walk uses OpenAI; any of the supported
vendors works the same way). Total provider spend for the whole tutorial: well under one cent.

## 1. Start it

```bash
git clone https://github.com/srinivas-reddy-gouru/pointsman.git
cd pointsman

export POINTSMAN_AUTH_PEPPER=$(openssl rand -hex 32)
export POINTSMAN_KEY_ENVIRONMENT=test
export POINTSMAN_ADMIN_USERNAME=admin
export POINTSMAN_ADMIN_PASSWORD=change-me-now
export OPENAI_API_KEY=sk-...

docker compose -f docker/docker-compose.yml up -d
```

Two of those exports are refused rather than defaulted if you skip them, on purpose: keys are
stored as keyed hashes, so the pepper must exist before the first key does, and every key
carries the environment segment (`pointsman_test_...`) so a production key in a test config is
refused by name. A deployment declares what it is.

**The first boot is slow, and slow is not stuck.** It downloads an 87MB embedding model and has
been measured taking 40 seconds on an idle laptop and three minutes on a busy one. This is what
patience looks like:

```bash
until curl -sf -o /dev/null localhost:8080/actuator/health/readiness; do sleep 2; done
echo up
```

When `up` prints, everything below works.

## 2. Send a request the wrong way first

```bash
curl -s -w "\n%{http_code}\n" localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"hello"}]}'
```

```
401
```

Refused - and this refusal is the point of the whole product. Your applications will never hold
your OpenAI key again. They hold **virtual keys** that you mint, that belong to an
organisation, that carry budgets, and that die individually when revoked. The provider
credential lives in exactly one place: the gateway's environment.

## 3. Mint your key

An organisation to own it, then the key:

```bash
ORG=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations \
  -H "Content-Type: application/json" -d '{"name":"my-team"}' | jq -r .id)

KEY=$(curl -s -u admin:change-me-now -X POST localhost:8080/admin/organizations/$ORG/keys \
  -H "Content-Type: application/json" -d '{"label":"tutorial","kind":"service"}' | jq -r .key)

echo $KEY
```

```
pointsman_test_77658dca...
```

Note the shape: the `test` segment is the `POINTSMAN_KEY_ENVIRONMENT` you exported, baked into
every key so environments cannot cross-contaminate silently. `kind: service` means the key
belongs to the organisation and survives people leaving; a `personal` key dies with its
creator's account. You had to choose because the wrong default is a security problem in one
direction and a surprise outage in the other.

This is the only time the full key is ever shown - the gateway stores a hash.

## 4. The first real request

```bash
curl -si localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","temperature":0,"messages":[{"role":"user","content":"Say hello in exactly five words."}]}'
```

`temperature: 0` is there on purpose. A request that names no temperature is sampled at the
provider's default, so the gateway treats it as a sampled request: the exact tier still serves a
byte-identical retry, but the semantic tier and request coalescing stay out of it unless you run
the cache in `full` or `probabilistic` mode (ruling R4 of the September 2026 review; before it
an absent temperature was silently treated as zero). Step 5 relies on the semantic tier, which
is why the request says zero.

The body is a standard OpenAI-shaped response - any OpenAI SDK pointed at
`http://localhost:8080/v1` with your new key just works. The headers are the gateway talking
to you:

```
X-Request-ID:       req-52aa5f5a     <- the id to search logs and the observe page with
X-Requested-Model:  gpt-4o-mini      <- what you asked for
X-Provider-Model:   gpt-4o-mini-...  <- what the provider says actually ran
X-Served-Provider:  openai           <- which provider row served it
X-Cache:            MISS             <- nobody asked this before
X-Cache-Threshold:  0.92             <- how similar a repeat must be to hit
```

Every claim in that block is a disclosure, not decoration: when routing substitutes, falls
back, or resolves an alias, more headers appear saying exactly what changed and why. The full
vocabulary, with the condition each header appears under:
[response headers](../reference/response-headers.md).

## 5. Ask again, pay nothing

Run the exact same curl again:

```
X-Cache: HIT-L1
```

Same answer, served from memory in a few milliseconds, zero tokens billed. Ask the same thing
in *different words* and the semantic tier answers - `HIT-L2` - which is the part that saves
real money on real traffic, where users rarely phrase things identically twice. How it decides,
and how to tune how aggressive it is: [tune the semantic cache](../how-to/tune-the-semantic-cache.md).

## 6. Your first routed request

So far every request named one model, so there was nothing to decide. Give the gateway a
decision to make: a **group** - a name that stands in front of several models. Stop the
gateway and start it again with one addition:

```bash
SPRING_APPLICATION_JSON='{"pointsman":{"routing":{"groups":{
  "chat":{"strategy":"weighted-random","candidates":[
    {"provider":"openai","model":"gpt-4o-mini","weight":9},
    {"provider":"openai","model":"gpt-4o","weight":1}]}}}}}' \
  docker compose -f docker/docker-compose.yml up -d gateway

until curl -sf -o /dev/null localhost:8080/actuator/health/readiness; do sleep 2; done
```

Now ask for the *name*:

```bash
curl -si localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"chat","messages":[{"role":"user","content":"Pick a number between one and ten."}]}' \
  | grep -iE "x-served-provider|x-provider-model"
```

```
X-Provider-Model: gpt-4o-mini-2024-07-18
X-Served-Provider: openai
```

Run it a handful of times and `X-Provider-Model` will mostly say `gpt-4o-mini` and occasionally
`gpt-4o` - the nine-to-one split you declared, decided per request by a loaded random draw.
Your application only ever says `chat`; moving traffic between models is now a gateway config
change, not a redeploy of everything that calls it.

## Where you are, and where to go

You have the whole shape now: a gateway holding the only provider credential, keys you mint
and can cap, a cache that turns repeats into free requests, and routing that decides per
request behind a stable name. Three natural next steps, in rising order of ambition:

- **Put a budget on that key** so it stops working when the money runs out:
  [issue keys and set budgets](../how-to/issue-keys-and-set-budgets.md).
- **Add a second provider** so the split crosses vendors:
  [add a provider and a model](../how-to/add-a-provider-and-a-model.md).
- **Replace the weights you guessed with weights the gateway learns** from how answers
  actually turn out: [turn on outcome learning](../how-to/turn-on-outcome-learning.md), and
  the [explanation of what it optimises](../explanation/how-the-router-learns.md) before you
  trust it.
