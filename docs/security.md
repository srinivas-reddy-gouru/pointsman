# Security posture

A gateway is a credential concentrator by definition. Every provider key your organisation holds
ends up reachable from one process, and every prompt your users write passes through it. That is
the deal you make when you put a gateway in front of your models, and it is worth being explicit
about, because the interesting question is not "is this software secure" — nobody can answer that
about anything — but:

> **What happens when the gateway itself is the compromised dependency?**

That question got sharper for everyone in early 2026, and it is the one this page answers. Each
control below is stated with where it lives in the tree, so you can check it rather than believe
it. The section at the end says what is NOT covered, including one gap found while writing this
page.

---

## If an attacker gets the database

**Key hashes are HMAC-peppered, not plain digests.** A virtual key is stored as hex
`HMAC-SHA256(pepper, raw)` (`identity/ApiKeyFactory.java`). The pepper lives in
`POINTSMAN_AUTH_PEPPER` and never in the database. A dump of the `api_keys` table therefore does
not let an attacker verify guesses offline — they would need the pepper too, from a different
place. A plain SHA-256 column would give them an oracle they could run at whatever rate their own
hardware allows.

**The gateway refuses to start without a pepper.** Not a warning — an `IllegalStateException`
naming the property, because keys hashed without one can never verify once a pepper is configured
later. The failure mode being prevented is a silent, permanent, unrecoverable corruption of every
key issued in the window.

**A changed pepper is a named startup failure, not a mass 401.** `PepperFingerprintGuard` records
a fingerprint of the pepper at first use and refuses to start when it stops matching, naming the
property. Without it, rotating the pepper by accident produces a gateway that rejects every key
in existence and gives the operator no reason why — a diagnosis that costs hours at exactly the
moment nobody has hours.

**Provider credentials are not in the data plane's snapshot.** `RegistrySnapshot.ProviderEntry`
carries `credentialRef` — a *pointer*, such as `env:OPENAI_API_KEY` — and `credentialPresent`, a
boolean recording whether that pointer resolved when the snapshot was built. Routing and health
can reason about whether a provider is usable without a secret ever entering the structure they
read. (One caveat to this, below.)

---

## If a key leaks

**Keys carry the environment they belong to.** The format is
`pointsman_{env}_{credential-id}_{secret}{checksum}` (`identity/KeyFormat.java`). A gateway
configured for `live` refuses a `test` key *naming both sides*, before any database lookup. The
prefix is the credential's own id, never part of the secret, so a leaked key prefix in a log is
not a partial secret.

**A rotated key tells its forgotten deployment.** `rotated_to` (V36) records the rotation window,
and the response header carries the remaining seconds — so the service nobody remembered to
update announces itself while it still works, rather than at the moment it stops.

**Unused and long-unused keys are distinguishable.** A coarse once-per-window idle recorder means
"never used since issue" and "last used four months ago" are different observable states, which is
what makes a revocation sweep possible at all.

---

## If prompts are sensitive

**Content is off traces and logs by default.** `pointsman.observability.otel.capture-content` is
`false`, and when enabled it is byte-capped by `capture-content-max-bytes` (default 2048). One
flag, defaulting to the private setting, with a bound on the exposure when it is turned on.

**Anonymous callers cannot share a cache scope.** Under `require-virtual-key=false`, every
anonymous caller would otherwise share the constant `_anon` scope — two different anonymous users
sending the same prompt would collide, and the second would read the first's completion.
`CacheScopes.anonScope()` appends a **per-request salt**, so anonymous traffic writes only to
itself. The cost is honest and stated in the code: anonymous traffic gets no cross-request cache
benefit. Correctness was chosen over hit rate.

**The cache is tenant-scoped as an invariant, not a convention.** Every cache key namespace
includes the tenant id, across every modality.

---

## If the control plane is reachable

**`POST /actuator/env` is operator-gated.** `SecurityConfig` puts `/actuator/refresh`,
`/actuator/env` and `/actuator/env/**` behind `hasRole("ADMIN")`; only `health`, `info` and
`prometheus` are public. The endpoint stays enabled because hot-reloading a threshold is worth
having, and `StartupPostureAnnouncer` names the risk out loud at boot — explicitly citing the
unauthenticated-actuator CVE class that hit a comparable gateway. A writable env endpoint is
remote code configuration; gating it is the entire difference between a feature and a breach.

**Guardrail credentials are global-only by ruling.** Webhook and Presidio secrets never take a
tenant-scoped value, and the ruling is enforced by sentinels at **five** surfaces rather than by
one check that a sixth code path could miss.

**Only the key that made a decision may rate it.** The learner's whole thesis is that it sees
correctness, and correctness arrives through `POST /v1/feedback` — so who may submit a rating is a
routing-integrity question, not a UX one. `RewardReporter.reportFeedback` rejects unless the
submitting key id equals the key id recorded on the decision. Not any valid key, and not even a
sibling key in the same organisation. An **anonymous decision can never be rated by anyone** (no
owner to match), and an **anonymous submitter can never claim one** (the real key id is used, never
the shared anonymous rate-limit bucket), so an anon caller cannot acquire ownership by colliding
into that bucket. Rejections are counted on `gateway.bandit.feedback.unauthorized`. The 5 rpm
feedback limit sits *behind* this check — it is a rate limit, not the authorization boundary.

**Learned posteriors are scoped per tenant and task.** One tenant's feedback cannot move another
tenant's routing. The key is `tenant:task_type` at all three points that touch it, verified end to
end rather than assumed: the gateway samples on `context.tenantId() + ":" + taskType`
(`BanditStrategy`), the learner keys one sampler per pair (`registry._arm_key`), and the reward
carries the same pair. **The caller never supplies the tenant** — on the feedback path it is split
out of the gateway's own server-side decision memo, so a caller controls only the decision id and
the rating. On the contextual path it is stronger still: the reward reuses the arm key stored when
the decision was made and ignores the wire values entirely.

**The audit trail is retained indefinitely, deliberately.** `RetentionService` purges five growing
tables and documents the one it does not: `admin_audit_events`. An audit trail that silently
self-deletes is worse than one whose growth is bounded by how much administration actually
happens.

---

## How the admin chain is authenticated, and what that costs

The control plane accepts two credentials and treats them differently, on purpose. A browser
signs in at `/admin/auth/login` and gets an `HttpOnly`, `SameSite=Strict` session cookie plus a
readable `XSRF-TOKEN`; every mutating request that carries a session id must echo that token.
Automation sends HTTP Basic and is exempt from the token, because there is no token to fetch
without a browser round trip and a machine client cannot be made to forge a request.

**What that exemption used to rest on, and why it was wrong.** The reason recorded in the code
was that a Basic request carries no browser-attached credential. Spring Security's own reference
manual says the opposite: applications using basic authentication are vulnerable to CSRF. The
default entry point sent `WWW-Authenticate: Basic` on a 401, so an administrator who opened an
`/admin` URL directly got the browser's native dialog; from that point the browser attached the
credential to every request in that path scope automatically, and none of the SameSite rules
that protect the cookie apply to it. The token check did not fire either, because it keys on a
session id and a Basic request has none. There is a 9.6-severity CVE published this year with
exactly this root cause in another project.

**Two layers now, and the second is the load-bearing one.** Neither chain challenges: a 401
carries the standard JSON envelope and no `WWW-Authenticate`, so no browser newly caches a Basic
credential. That alone would not be enough, because it does nothing about a credential cached
before the change, a `user:pass@host` URL, or credentials set by script. So every mutating
control-plane request also passes an origin check, whatever it authenticated with:
`Sec-Fetch-Site: cross-site` is refused; if that header is absent an `Origin` naming another
host is refused; if neither is present the request is allowed, because it did not come from a
browser and has no ambient credential to ride. That last rule is what keeps curl, CI and the
load-test harness working, and it is the standard treatment rather than a concession.

The check covers `/admin/**` and, on the other chain, `/actuator/refresh`, `/actuator/env` and
`/internal/**` — which had CSRF disabled entirely and Basic enabled, and where `POST
/actuator/refresh` takes no body and no content type at all, making it the cleanest cross-site
target in the tree. The data plane is deliberately excluded: a bearer key is not ambient, and
calling `/v1/**` from a web app on another origin is an ordinary way to use a gateway.

**The visible cost.** An operator can no longer authenticate to `/admin` by typing the URL into
a browser and filling in the native dialog. That is the point, not a regression: the dashboard's
login form is the browser path and Basic is the automation path. Stated here so the first person
who tries it knows it was decided rather than broken.

**Where this is still short of the industry's direction.** Jenkins exempts API tokens from its
CSRF check while still demanding one for a real password, which is structurally sound rather
than defence in depth; Grafana, Kibana and Kubernetes have all moved their machine callers to
tokens and away from Basic. A control-plane machine token is the shape to aim at, and it is not
in v0.1.

## What the stack publishes

The quick start is a deployment. Until the September 2026 review it was also the widest hole in
the project, and the reason is worth stating plainly rather than as a changelog line: every
control this gateway enforces is enforced **in Java, against Redis and Postgres**. Reaching those
stores directly does not defeat the controls; it walks around them. A client on the Redis port
can reset a rate-limit counter, read another tenant's cached answers, or drop the budget keys,
and no Java code is involved in any of it.

`docker/docker-compose.yml` published Postgres, Redis and RedisInsight with mappings that named
no bind address (`"${POINTSMAN_PG_HOST_PORT:-5432}:5432"` and its siblings), which Docker
publishes on **every** host address, not on loopback. The Postgres
password was the sample from the file, Redis had no `--requirepass` at all, and RedisInsight is a
full administrative UI over the same data with no login. On a laptop behind a router that is
survivable. On a cloud VM, a shared office network, or any host whose ports are reachable, the
sample password was the whole authentication story.

**What the default stack publishes now**

| Published by default | Not published |
|---|---|
| the gateway, `8080` | Postgres, Redis, RedisInsight |
| the dashboard, `3001` | Prometheus, Grafana |
| | the learner (already unpublished) |

The two that remain are the two a person came to use, and both authenticate, with one stated
exception: the gateway refuses a `/v1/**` request without a virtual key and an `/admin/**`
request without a session or HTTP Basic, and the dashboard proxies both to it same-origin. The
exception is four actuator paths that are `permitAll` on the same port by design - `health`,
`health/**`, `info` and `prometheus` - because an orchestrator probes unauthenticated and a 401
probe reads as a dead instance. So un-publishing Prometheus withholds its query API and its
history, not the current series: anyone who can reach `8080` can scrape them. They carry model
names, volumes, latencies and error rates, and no tenant tag. If that matters in your
deployment, put the gateway behind something that authenticates `/actuator/prometheus`, or
scrape it over a network only the collector can reach.

Everything else reaches everything else over the compose network, where `postgres:5432` and
`redis-stack:6379` resolve without any host port existing.

Opt-in profiles are loopback-bound rather than unqualified for the same reason: the tracing
collector (`4317`, `4318`), Tempo (`3200`) and the demo's WireMock arms (`8089`) publish on
`127.0.0.1` only. An OTLP receiver open to the network accepts spans from anyone, and a
programmable HTTP stub open to the network is a programmable HTTP stub open to anyone.

**Getting a host port back when you want one.** The dev overlay republishes the stores and the
observability pair on `127.0.0.1`:

```bash
docker-compose -f docker/docker-compose.yml -f docker/docker-compose.dev.yml up -d
```

It is a separate file rather than a Compose profile because profiles gate whole services and
these services must always run; the question is only whether the host can reach them. (Binding
everything to `127.0.0.1` in the base file would have been the one-file alternative; publishing
nothing at all is the stronger default, so that is what the base file does.) The
`POINTSMAN_*_HOST_PORT` variables still choose the port. `ComposeExposureGuardTest` fails the
build if a port in the base file is neither loopback-bound nor one of the two authenticated
ingress ports, so this ruling regresses loudly rather than silently. `docker/docker-compose.minimal.yml`
keeps its ports, because running the gateway yourself against those two containers is the entire
purpose of that file, and binds them to `127.0.0.1` too.

**The false comfort this replaces.** `docker/gateway.Dockerfile` runs the gateway as a non-root
user, which is correct and which protects nothing here. Container hardening addresses what a
compromised process can do inside its own container. It has no bearing on a backing service
published to the network, because the attacker never touches the gateway process at all. The two
are unrelated defences and only one of them was in place.

**What is still yours to do before this faces anything.** The sample credentials are still
samples, and two of the three are now knobs rather than instructions: set `POSTGRES_PASSWORD`
and `GF_SECURITY_ADMIN_PASSWORD` in `docker/.env` and both take effect, with the Postgres value
read by the database and the gateway from the same variable so they cannot drift apart.

Redis is the honest exception. `REDIS_ARGS` sets no `--requirepass`, and adding one would not
work on its own, because the gateway has no Redis password setting to match it - nothing in
`application.yml` binds `spring.data.redis.password`. So Redis is protected by network placement
alone, which is a defensible v0.x posture only for as long as the port stays unpublished. Adding
the setting is filed in `docs/project/process/findings.md`.

Not publishing a port is a default that stops an accident; it is not a substitute for a
credential, and this section is the list of the credentials it is not substituting for.

## Outbound destinations

**The boundary.** No client request field chooses where the gateway connects: unknown request fields are dropped, tools
are forwarded and never run, `image_url` parts are passed to the provider unfetched, and routing headers only choose
among providers already in the registry. The destinations are set by two parties:

- the **operator at deploy time** (environment and `application.yml`): `OPENAI_BASE_URL`, the code-backed Anthropic and
  Ollama base URLs, the policy service, Jev, the hosted embedder, Presidio, Prometheus, OpenTelemetry. These are the
  operator's own configuration and are trusted as such;
- a **platform ADMIN through the API** while the gateway runs: registry provider rows' `base_url` (and the probe that
  calls it at once, returning part of any error) and the external guardrail URLs (OpenAI/Mistral moderation, Azure
  Content Safety, the webhook). TENANT_ADMIN and WORKSPACE_ADMIN cannot set either: their guardrail overrides are stored
  but never read for a destination.

Beside those, the **packaged software itself connects out at startup**. This is not configurable through any request or
admin API, and the egress policy below does not judge it. Observed on a fresh v1 installation on 11 October 2026:
- the gateway fetches DJL's native libraries from `publish.djl.ai` at first boot;
- the cache store's bundled RedisInsight fetches content from GitHub.

The gateway image sets `OPT_OUT_TRACKING=true`, so DJL no longer reads the cloud metadata service or sends telemetry. See
[startup network dependencies](how-to/deploy.md#capacity-and-observability).

The second set is where server-side request forgery lives: an ADMIN credential (or a session riding it) that can point a
provider at `169.254.169.254` gets the gateway to call the cloud metadata service with every tenant's traffic, or to scan
the internal network through the probe.

**What the gateway enforces** (`EgressPolicy`, `pointsman.egress.*`), for every admin-set destination, at two points
(review 56 corrected the second): when it is written or imported (a forbidden destination is refused; an unresolved one
may be stored, unverified), and when it is USED - a provider's client is built only after a successful address decision
(a refusal is an unbuildable adapter, recorded NOT_SENT, nothing sent or charged), and an external guardrail's
admin-set URL is judged on every call, through the real transport, so a row stored before the rule (or while its name did
not resolve) is caught too; a refused guardrail destination receives nothing and the rule fails by its own posture.
Deploy-time boot URLs are the operator's own configuration and are not judged:

| Destination resolves to | Default | To permit |
|---|---|---|
| a public address | allowed | - |
| link-local or cloud metadata (169.254.0.0/16, fe80::/10, 100.100.100.200, fd00:ec2::254, 192.0.0.192) | **refused** | `pointsman.egress.allow-link-local=true` (never needed for a provider) |
| loopback, private, CGNAT, unspecified, multicast | **refused** | list the host name, address or CIDR in `pointsman.egress.allowed-private` |
| nothing (does not resolve, or an empty answer) | may be STORED as unverified; never ACTIVATED - no provider client is built and no guardrail call is made until it resolves to a permitted address | - |

Every address a host resolves to is judged; one internal answer refuses it. The guardrail transport is its own
client: it posts through `HttpURLConnection`, which Spring configures not to follow redirects for POST, and
`GuardrailDestinationRuntimeTest` proves the redirect target is never reached. URLs need `http(s)`, a host and no
user-info; `Host` is a reserved `extra_headers` name. The hand-built provider clients never followed redirects, and the
Boot-built ones (code-backed providers, the learner client) no longer do (`spring.http.client.redirects`,
`spring.http.reactiveclient.redirects` = `dont-follow`); a 3xx from a row-built provider is an upstream error, not an
empty completion (before batch 55 a 302 was served as one). The evaluation stack lists its `demo-arms`; the v1 profile
lists nothing; the load-test probes list their `wiremock`.

**What it is NOT: egress isolation.** The check runs at write and at client build; the HTTP clients resolve the name
again when they connect. A name whose DNS answer changes in between (rebinding), or a provider host that later moves,
is not caught by the application - a live fixture showed exactly that: with no network rule, a cached provider client
followed a changed DNS answer to a private address and was served. The operator-set destinations are not judged at all.
IPv6 destinations are judged by the same rule, but no network control below was exercised over IPv6.

**Network enforcement is the operator's prerequisite; Pointsman does not install it.** A deployment that must guarantee
the gateway cannot reach internal addresses enforces it below the application. What this repository has tested is ONE
control, in a disposable Docker fixture (batch 59, `d1-netfx`):

- an IPv4 OUTPUT rule set in the **gateway container's own network namespace**: accept loopback, established replies,
  the DNS resolver, the stores (Postgres, Redis, the policy service) and the allowed provider address; REJECT
  169.254.0.0/16, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 and 100.64.0.0/10. With it, the same DNS change was
  rejected at connect time (the forbidden receiver got nothing, the request failed with a typed error, the rule's
  counter rose) while the allowed provider was still served.

Its limits, which are the limits of the claim: IPv4 only; one allowed-to-private rebinding direction; rules installed in
an already running container (they do not survive a container re-creation unless the operator's own mechanism applies
them before provider traffic - none is shipped); the default OUTPUT policy stays ACCEPT, so this is a deny-by-address
list for internal ranges, not a default-deny allowlist of every destination. A cloud security group, a Kubernetes
NetworkPolicy, IMDSv2 / hop-limit 1, and a real metadata service were **not** exercised and are not qualified here; they
remain the operator's to choose and verify.

**Not supported:** an `internal: true` Docker network with an HTTP egress proxy. The gateway's outbound clients are not
configured to use a proxy (the row-built JDK client sets none and honours only JVM proxy system properties nobody sets;
the streaming client does not read them), so on an internal network an allowed provider is unreachable. Do not use that
pattern with this release.

The application rule is validated by `EgressPolicyTest` and `EgressPolicyProductionWiringTest` (controlled DNS; the
shipped gateway always resolves for real), `OpenAiCompatibleProviderTest` (build-time refusal, redirects sync and
streaming), `RequestPathRefusalIntegrationTest` (a stored forbidden row is NOT_SENT, uncharged), `RegistryProviderGuardTest`
(refusal at the admin write) and `GuardrailDestinationRuntimeTest` (guardrail URLs, redirects 301/302/303/307/308).

## The supply-chain question, briefly

The gateway is a Maven artifact on a JVM. A Maven dependency has no install-time code execution,
which is a different exposure profile from an ecosystem where installing a package runs code.
That is one factual sentence and it is where it ends: Maven Central has its own risks, a build
plugin absolutely does execute, and nothing here makes this stack immune to a compromised
upstream. It is a difference in one attack step, not a category difference.

---

## What this does NOT protect against

Stating these is the point of the page. A control list without them is marketing.

**`extra_headers` refuses credential-shaped names — a name check, not a secret boundary.** Both
write doors (admin CRUD and import) refuse `Authorization` (the gateway owns it) and
credential-shaped names (`x-api-key`, `api-key`, `x-goog-api-key`, `x-auth-token`,
`x-access-token`, `proxy-authorization`, `cookie`) with a steer to `credential_ref`. The surfaces
that leave the write path are redacted: the import plan's diff and the export carry key names
plus a change digest, never a header value, and the redaction sentinel is refused on re-import
(ruled: redaction wins over round-trip fidelity — a header-carrying export cannot reproduce the
exported state, and says so in place). The admin audit trail never receives header values; a test
pins that so it stays true by enforcement rather than accident. What remains: a secret pasted
under an *unlisted* name still reaches the `providers` row and the data-plane snapshot as
plaintext — a name-based refusal cannot see it. The structural fix, `env:` indirection on header
values (the same pointer grammar `credential_ref` uses), is filed for after the tools arc.

The change digest itself deserves one honest sentence: it is 6 bytes of unsalted SHA-256, and
redaction is name-blind by design, so low-entropy values get digested too — a tenant name, an
environment label, a version string. An unsalted 48-bit hash of a low-entropy value is
recoverable with a wordlist, and the export lands in git, where an attacker has time. The digest
answers "did it change"; it is not a confidentiality guarantee for low-entropy values. (The leak
is marginal — the key name survives redaction anyway and already tells a reader what kind of
value sat under it — which is why the implementation stays as it is.)

**The policy service is unauthenticated, and network placement is its entire boundary.** The
two controls above are **GATEWAY controls, not learner controls** — and that distinction is the
whole point, because a reader would otherwise assume the protection travels with the data. It does
not. The learner has no authentication of any kind: no API key, no bearer token, no dependency
guard. For the same reason its configuration is a separate file (`docker/learner.env`,
never the gateway's `.env`), so the provider keys and admin credentials never sit in its environment. Anyone who can reach it can `POST /policy/reward` with an arbitrary
`(tenant, task_type, arm, reward)` and move any tenant's posterior directly, bypassing the
ownership check entirely — that check lives one process away, in the gateway.

**So the learner must not be reachable from anywhere a caller can get to.** It is no longer
published to the host by default (`docker/docker-compose.yml`); the gateway reaches it over the
compose network at `http://policy-service:8081`, and the host publish is commented out for local
debugging only. If you deploy it yourself, put it somewhere only the gateway can reach.

The successor is named rather than left to omission: the real fix is a shared secret between
gateway and learner, or the learner deriving the tenant from something it can verify instead of
trusting its caller. "Network placement is the whole boundary" is a defensible v0.x posture; it is
not a permanent one, and it should not become permanent by nobody writing down what replaces it.

**An operator with ADMIN can read and change the control plane.** That is what the role is. There
is no protection here against a compromised administrator credential, and the audit trail is the
mitigation — detection, not prevention.

**Provider-side compromise is out of scope.** If a provider is breached, prompts sent to it were
sent to it.

**Guardrails in v0.1 are rule-based only.** No PII classifier, no jailbreak model. Regex has false
positives and false negatives, which is why PII redaction ships opt-in and shadow-first rather
than on by default. Do not read a guardrail as a boundary.

**Single-instance assumptions remain in places.** Circuit-breaker state is per-instance in v0.1,
and the policy service must run single-worker while decision correlation is process-local.

---

*Every claim above was checked against the source tree rather than recalled. The `extraHeaders`
gap was found during that check, which is the argument for doing it that way.*
