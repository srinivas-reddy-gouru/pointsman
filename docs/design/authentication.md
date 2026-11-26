# Authentication and identity design

A customer should be able to revoke one application's access without rotating the company's provider account. An administrator needs different privileges from that application. And a provider credential should never become a shortcut around either boundary. These requirements led us to separate virtual keys, administrative authentication and upstream secrets.

The interesting design decision is not simply “use API keys.” It is where identity becomes authoritative, how replicas cache it, and what to return when that authority is unavailable.

<div class="architecture-context">Engineering story · v1 implementation · Future work is labelled separately</div>

## Three credentials, three trust boundaries

Consider an application key leaked from a test script. We want to revoke that application's access without distributing a replacement provider secret to every customer. Now consider an administrator changing the application's model permissions. That administrator needs management authority, not permission to impersonate every inference request. Separating these credentials makes each incident smaller and easier to explain.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="identity-trust-boundaries.svg" alt="Trust boundaries: application virtual keys enter the data-plane filter; administrative sessions or Basic authentication enter a separate management chain; provider credentials are resolved only for an authorized upstream deployment. PostgreSQL stores key digests and identity metadata." loading="lazy" />
</div>

*Follow the credential, not just the HTTP connection. None of the three credential types is a substitute for another.*

The virtual key's visible format helps reject malformed input cheaply, but a checksum is not a secret. Authentication depends on resolving its keyed digest and checking the resulting identity. The HMAC pepper is the operator-held secret that makes that digest usable; it is not the provider API key. Keeping the pepper stable is therefore part of keeping existing application credentials usable after a restart or restore.

## The expiry bug that a warm cache hid

Our development history records a specific mistake: the cached identity bundle originally carried a boolean computed when it was loaded, without carrying the expiry instant into every authentication decision. A key could expire while the bundle stayed warm. No database change occurred at the moment the clock crossed the deadline, so an invalidation channel had nothing to announce.

We changed the bundle to carry the authoritative expiry and made authentication compare it with the clock on every request. Cache lifetimes are also bounded by the relevant deadline, but eviction is no longer the security decision. The Redis metadata namespace changed so an old serialized bundle could not silently retain the old behavior.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="identity-expiry-timeline.svg" alt="Expiry timeline: a bundle is cached before the deadline; a request before expiry may authenticate; a request at or after expiry is denied even if metadata is still cached. Revocation is a separate database change propagated by invalidation and bounded cache lifetime." loading="lazy" />
</div>

*Time passing is not a pub/sub event. Expiry is checked against the clock; revocation propagation still has its own consistency boundary.*

This gives us a concrete lesson rather than a generic recommendation to “cache carefully.” Cache data that can support a fresh decision, not just the result of a decision made earlier. It also explains why fixing expiry does not prove instant revocation across replicas: one is a known timestamp, while the other is a new state change that must propagate.

<details><summary>What a 401 and a 503 tell the caller</summary><p>A malformed or expired key provides enough information to deny authentication. An authoritative identity-store failure does not provide that information. Converting the latter into “unknown key” would falsely blame the customer and could populate a negative cache with an infrastructure error. The resolver preserves this distinction so operators can investigate availability without weakening authentication.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="authentication"></div>

<span id="design-decisions"></span>

## The choices behind the credential boundary

We use opaque virtual keys whose persisted representation is an HMAC digest. Compared with putting all mutable grants into a self-contained token, resolving an identity lets the operator change expiry, parents and access centrally. The cost is a dependency on identity state and a deliberate cache-consistency policy.

PostgreSQL owns the durable record. Short-lived process and optional Redis caches reduce repeated lookup work. Post-commit invalidation speeds propagation, but cached metadata can survive a missed message until its TTL. We therefore do not describe revocation as instant across every replica. Expiry is still checked against the clock on each authentication.

A missing or invalid credential and an unavailable identity store mean different things. The first is a 401. The second can be a 503 because the gateway cannot establish authority. Treating both as “bad key” would hide an infrastructure incident from the operator and mislead a valid customer.

### Multiple gateways do not imply shared browser sessions

Application keys resolve against shared identity state. Administrative browser sessions have a different lifecycle and remain instance-local in the supported deployment; a failover may require a new login. Neither a proxy nor Redis response caching automatically makes those sessions shared. The learner's private service boundary is separate again.

## Why this design

Virtual keys let an operator revoke one integration, attribute usage, restrict models and apply budgets without distributing provider secrets. The gateway stores an HMAC-SHA256 digest under an operator-held pepper; the raw key is returned once at creation. Its structured format and checksum detect malformed or wrong-environment input before database work. The checksum is a format check, not authentication.

## Data-plane flow

1. The `/v1/**` filter extracts the bearer key. Missing credentials are refused when virtual keys are required. An optional local trial mode permits a shared anonymous identity; a present invalid key never silently becomes anonymous.
2. Validate format, checksum and environment, then resolve the identity once for the request.
3. Resolve through a short-lived process cache, optional Redis metadata cache, and PostgreSQL. Redis cache failure falls back to the remaining identity sources; an authoritative store failure is not an invalid-key verdict.
4. Check the key, referenced parents, owning account when applicable, and its expiry against the clock. An expiry deadline is checked on each authentication even when metadata came from a cache.
5. Build the effective model allow set and scope path. Downstream admission uses this identity; it does not trust a tenant name supplied by the application.

## Authorization and hierarchy

Scoped grants already decide administrative authorization by default (`POINTSMAN_AUTHZ_CORE_DECIDES=true`), with a documented compatibility fallback for existing gates. Application requests still use the fixed organization/application/user/key policy path (`POINTSMAN_DATAPATH_TREE_ENABLED=false`). These switches govern different decisions. Creating a scope or viewing a policy preview does not enable tree enforcement.

Read [policy-based authorization](authorization.md) for the architecture, scopes, grant roles, delegation, inheritance, model-policy composition, subject limitations and failure behavior. Grants combine by strongest role; model permissions combine by intersection. The Python routing learner is a separate subsystem.

Model access is narrowed by the effective allow set and registry lifecycle/capabilities. Empty permission is a denial. Key-owned restrictions and inherited restrictions are distinct; use effective-policy reads when checking which rule actually binds.

Admin sessions and HTTP Basic administration use a separate security chain. Session-based mutations require CSRF protection, and authorization is checked server-side. Hiding an action in the dashboard is not an access-control boundary. Provider credentials are resolved server-side for the selected deployment/credential member and are not substitutes for a virtual key.

## State and consistency

| State | Owner | Consistency consequence |
|---|---|---|
| Key digest, parents, expiry and grants | PostgreSQL | Durable authority; pepper must be stable and protected |
| Identity metadata | Process cache and optional Redis | TTLs and post-commit invalidation bound staleness; not instant global revocation |
| Scope projection and policy changes | Administrative transaction and change notifications | A failed transactional projection must not leave a partially applied identity change |
| Rotation window | Stored expiry/rotation metadata | Old keys work only through the configured grace deadline; rotation headers tell clients to migrate |

## Failure behavior

| Condition | Behavior |
|---|---|
| Malformed, unknown, inactive, expired or wrong-environment key | 401 |
| Identity lookup cannot establish an authoritative answer | 503; do not tell a valid customer their credential is wrong |
| Valid identity requests an unauthorized model or admin target | Denial at the relevant authorization boundary |
| Redis identity cache unavailable | Fall back to process cache/PostgreSQL; not a blanket authentication bypass |
| Missed invalidation | Cached metadata may remain stale until its TTL; expiry is still checked against time |

## Operating and verifying it

Require virtual keys on exposed deployments, terminate TLS at a trusted boundary, preserve the pepper across restarts, and keep admin/session access separate from application traffic. Check active-parent changes, revocation, rotation, expiry, cross-tenant requests and effective model permissions. Do not place real keys in documentation, browser examples or log searches.

Implementation anchors: `identity/ApiKeyAuthFilter`, `IdentityResolver`, `KeyFormat`, `IdentityAdminService`, `EffectiveAllowSetCalculator`, `core/authz` and `config/SecurityConfig` under the gateway source. Use [key and budget setup](../how-to/issue-keys-and-set-budgets.md), [team hierarchy](../how-to/build-a-team-hierarchy.md), [security](../security.md) and [configuration reference](../reference/configuration.md) for supported settings and commands.

## What we worked on and what the tests establish

The implementation validates key format before expensive lookup, checks parent activity and expiry, and separates security chains for application and management traffic. The qualification exercised application identities through both gateway replicas with attributed accounting. It did not establish a global revocation-latency bound or cross-region session failover.

Operationally, the pepper is part of recovery: losing it prevents the stored digests from resolving the existing keys. It needs protected retention, not casual rotation as an ordinary setting. [Security guidance](../security.md) · [Supported topology](../supported-topology.md)

## Try identity behavior without sending inference traffic

### Pointsman exercise

Create a disposable key with the supported [key workflow](../how-to/issue-keys-and-set-budgets.md). Use the model-list endpoint to check authentication before and after its configured expiry. Keep the test on a known replica, then repeat against the other replica to avoid accidentally testing only one warm cache.

```bash
curl -sS -D - "$POINTSMAN_URL/v1/models" \
  -H "Authorization: Bearer $POINTSMAN_KEY"
```

Record the response time, status and replica alongside the configured deadline. Do not publish the key or include it in screenshots. For a revocation exercise, record the administrative commit and observe both replicas separately; do not treat the expiry result as a measured revocation deadline. A 200 response is an authentication observation for this endpoint, not proof that the key may call every model returned by another user's session.

### Pattern for another project

This pseudocode is a design sketch, not the complete Pointsman filter. Its essential point is that a warm identity does not skip time-sensitive validation.

```text
metadata = resolve_identity(key_digest)
if authoritative_lookup_failed:
    return identity_service_unavailable
if metadata is absent or not metadata.active:
    return unauthenticated
if metadata.expires_at is set and now >= metadata.expires_at:
    return unauthenticated
return identity_with_effective_permissions(metadata)
```

A useful test loads the metadata before expiry and advances an injected clock without evicting it. The next authentication must still refuse. Add separate tests for inactive parents, cache failure, wrong-environment keys and a missing authoritative record; these are different branches, not interchangeable invalid-key fixtures.


## What we plan to improve

We want revocation propagation to be visible per replica, including cache age and missed invalidations. Shared administrative sessions and stronger revocation acknowledgements need explicit consistency and outage designs before we claim them. These are proposed improvements; current operators should plan for TTL-bounded metadata staleness and administrative re-login.
