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
configured for `prod` refuses a `test` key *naming both sides*, before any database lookup. The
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

**The audit trail is retained indefinitely, deliberately.** `RetentionService` purges five growing
tables and documents the one it does not: `admin_audit_events`. An audit trail that silently
self-deletes is worse than one whose growth is bounded by how much administration actually
happens.

---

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
