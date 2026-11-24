# Security posture

Pointsman holds provider credentials and processes application prompts. Its security boundary includes the gateway, administrative access, backing stores, optional external checks and the network around them. This page describes controls and their limits in the qualified source; deployment settings still matter.

## v1.0.0 scan status, 23 November 2026

All twelve built v1.0.0 images, the eleven published ones and the development RedisInsight
image, were re-scanned on 23 November 2026 with a vulnerability database updated that day. 106 scanner occurrences remain: gateway 4, postgres 61,
redisinsight 1 and grafana 40. Each has an assessment bound to its exact artifact,
feature set and configuration; none is suppressed by an ignore file or a severity
downgrade. No secrets were found in any image.

The re-scan found one new HIGH finding, CVE-2026-86144 in the dashboard image's
`libxml2`. Only the optional XSLT and njs nginx modules link that library, and the
shipped configuration loads neither. The dashboard image was nevertheless rebuilt
with the fixed `libxml2` 2.13.9-r3, as one layer whose filesystem diff is the library,
apk's package database and apk's log. It scans with no findings, its 33 served assets
are byte-identical, and its packaged deployment check passed twice. The image digest is
in the [v1.0.0 release notes](release-notes-v1.0.md#images). This is not a
zero-vulnerability claim.

The paragraphs below record the 20 November remediation and still describe the
release images other than the dashboard.

### 20 November remediation

The unused MCP
SDK is absent from the gateway JAR, and the new proxy's OpenSSL update removes the
identified fixable findings. Gateway and learner runtimes run nonroot, read-only,
without capabilities or privilege escalation in the reviewed profile. Those
controls reduce exposure; they do not patch a vulnerable library.

The replacement UBI 10 gateway image has zero reported operating-system findings
in two scans covering 155 packages. The exact application JAR is unchanged. Two
fresh 168-check runs prove native tokenization and ONNX embedding, streaming,
durable accounting and recovery across two replicas. This is bounded runtime
evidence, not a new endurance or host/storage-HA claim.

Four raw Spring vulnerability occurrences remain visible. The compatible 6.2.20
fixes require enterprise access; public 7.0.9 fixes require a separate framework
migration. Two fresh runtime inventories and complete application-class checks
found none of the required XSLT views, SSE view fragments or WebFlux functional
routes. The resulting not-affected assessment applies only to this exact JAR and
verified configuration; extensions or route/view/configuration changes invalidate
it. Spring 6.2.19 itself is not patched. No scanner ignore file or severity downgrade
is used to declare the release clean.

Learner and Redis replacements have paired clean scan results. PostgreSQL and
RedisInsight retain their explicit, narrowly supported dispositions. Monitoring
remediation and final combined packaging were completed for the release review package. See the
[runtime remediation record](project/record/runtime-remediation-2026-11-20.md)
and the [two-replica validation record](project/record/qualification-two-replica-2026-11-20.md).

## If an attacker gets the database

Virtual keys are stored as `HMAC-SHA256(pepper, raw)` digests. `POINTSMAN_AUTH_PEPPER` is held outside the database. A database dump alone does not supply that pepper or the original random key. The gateway refuses startup without the required pepper, and `PepperFingerprintGuard` detects an unexpected change rather than silently invalidating every existing key. Protect and back up the pepper separately; changing it is not ordinary key rotation.

Registry snapshots hold a provider `credentialRef`, such as `env:OPENAI_API_KEY`, rather than copying the resolved provider secret into routing metadata. This protection does not cover arbitrary secrets pasted into other fields. Treat database backups, configuration exports and administrative access as sensitive.

## If a key leaks

Virtual keys carry an environment, credential identifier, random secret and checksum. The filter rejects malformed or wrong-environment keys before lookup. The checksum only detects format errors; the digest comparison establishes identity.

Revoke a leaked key or rotate it through the supported workflow. Rotation records a grace deadline and communicates the remaining window through response headers. Identity caches and invalidation bound revocation propagation; do not assume instantaneous global revocation. Expiry is checked against the clock even for cached metadata. See [authentication design](design/authentication.md) and [key management](how-to/issue-keys-and-set-budgets.md).

## If prompts are sensitive

OpenTelemetry content capture is off by default (`pointsman.observability.otel.capture-content=false`). When enabled, it is byte-capped by `capture-content-max-bytes`. Review all retention, trace, request-inspection and export settings before sending sensitive prompts; disabling one trace option is not a claim that no component retains content.

Cache namespaces bind tenant scope. Anonymous evaluation traffic uses a per-request salt for cache scope, preventing different anonymous users from reusing each other's answers. That deliberately removes cross-request anonymous cache benefit.

External moderation, webhooks, hosted embeddings, optional context processing and model providers can receive content. Choose these services and their credentials according to the deployment's data-handling requirements. Local or external guardrails have false positives and false negatives; they do not prove that all sensitive content was removed.

## If the control plane is reachable

Administrative mutations require server-side authorization. The scoped authorization core is enabled by default; the scope-tree application request path is separately disabled by default. Read [policy-based authorization](design/authorization.md) for inherited grants, delegation, tenant boundaries and the compatibility fallbacks. Policy previews do not prove every subject restriction is enforced on live requests.

Administrative authentication is separate from application keys. Browser sessions use an `HttpOnly`, `SameSite=Strict` cookie and CSRF-token checks. HTTP Basic remains an automation authentication path. The gateway does not issue a browser Basic challenge, and mutating control-plane requests also undergo origin checks: cross-site fetches and mismatched origins are refused. Headerless machine clients remain supported. Basic credentials must still travel over TLS.

`/admin/**`, sensitive actuator paths and `/internal/**` have controls distinct from the bearer-authenticated `/v1/**` API. A hidden dashboard button is not authorization. A compromised platform administrator can read and alter configuration, provider destinations and policies; an audit trail helps detection but cannot make that administrator unprivileged.

Feedback ownership is also enforced at the gateway. Only the key that owns an eligible decision may submit its rating; anonymous decisions cannot acquire an owner through a shared anonymous rate-limit bucket. Learner state is scoped by the gateway's attributed tenant/task, not an arbitrary caller-supplied tenant name. These checks do not extend across an exposed learner endpoint.

## What the stack publishes

| Surface | Base Compose posture | Deployment responsibility |
|---|---|---|
| Gateway and dashboard | Published ingress ports | TLS, ingress restrictions and strong application/admin credentials |
| PostgreSQL and Redis | No default host-published store ports | Private networking, credentials, persistence and least privilege |
| RedisInsight, Prometheus and Grafana | No default host-published management ports | Keep administrative tools restricted |
| Policy service | Private Compose network | Do not expose its unauthenticated mutation endpoints |
| Optional developer/tracing/demo ports | Loopback-bound overlays/profiles | Do not treat development exposure as a production boundary |

The gateway allows unauthenticated health, info and Prometheus endpoints. Hiding the standalone Prometheus server does not hide `/actuator/prometheus` on the gateway port. Restrict those routes at ingress if their operational information should be private.

Replace sample PostgreSQL, Grafana and gateway-admin credentials. The gateway has separate `REDIS_CACHE_PASSWORD` and `REDIS_COUNTER_PASSWORD` bindings for its cache and counter clients. Configure matching server-side authentication when using them; a client password variable alone does not secure Redis. The qualified v1 profile also separates counter and cache stores and constrains destructive counter-store operations. Inspect the chosen Compose overlay rather than assuming the evaluation stack has the same protections.

Store isolation is essential: direct access to Redis or PostgreSQL can bypass controls implemented in the gateway. A non-root gateway container does not prevent an attacker from connecting directly to an exposed store.

## Outbound destinations

Application request fields do not choose arbitrary gateway destinations. Tool calls are forwarded, not executed; image URLs are passed to providers rather than fetched by the gateway. Provider connections and external checks are configured by the operator or authorized administrator.

`EgressPolicy` validates admin-configured provider/guardrail destinations at write time and use time. Default decisions reject link-local/metadata, private, loopback and other disallowed address classes unless explicitly permitted. An unresolved destination can be stored as unverified but cannot be activated until it resolves to permitted addresses. All resolved addresses are considered. URL user-info is rejected, reserved headers cannot override the host, and supported clients do not follow redirects into a different destination.

These checks do **not** provide network egress isolation. Clients do not pin a checked DNS result for every future socket, so DNS changes/rebinding and other process-originated traffic still require network controls. Deploy-time service URLs are trusted operator configuration and are not all judged by this policy. Public internet destinations are generally permitted; this is not a default-deny provider allowlist.

First-boot dependencies can also connect out: each gateway replica downloads the DJL native libraries from `publish.djl.ai` into its own model cache. On a fresh installation of the release images on 24 November 2026 no other container connected outside its network; the development RedisInsight image, which is not published, fetches content of its own. `OPT_OUT_TRACKING=true` disables DJL telemetry in the gateway image. See [startup dependencies](how-to/deploy.md#capacity-and-observability).

Use deployment-level egress rules for the destinations the process may reach, while retaining required DNS and service access. An `internal: true` Docker network plus HTTP proxy variables is not a supported universal egress-proxy configuration for these clients.

## Monitoring dependency boundary

The monitoring rebuilds preserve the full collector distribution, Grafana's signed plugins and the existing metrics/trace interfaces. Their source versions, dependency locks and output hashes are pinned. The [runtime remediation record](project/record/runtime-remediation-2026-11-20.md) describes the replacements and their paired validation; the [monitoring security assessment](project/record/monitoring-security-assessment-2026-11-20.md) retains the scanner findings and their exact scope.

The shipped Grafana configuration leaves **Grafana's own internal/plugin tracing disabled**. Five findings in the signed Loki and Influx plugins become relevant when that tracing is enabled. Do not enable it or add auto-instrumentation under the current assessment; use patched signed plugins and revalidate first. This does not disable Pointsman request tracing through the collector and Tempo. Installing different plugins or changing these settings also invalidates the corresponding assessment. No unsigned-plugin exception is required.

## What this does NOT protect against

- **A compromised gateway process or administrator.** They can access credentials and content available to that process or role. Reduce their permissions and monitor changes.
- **Plaintext secrets in an unrecognized extra-header field.** Credential-shaped names are refused and export/audit surfaces redact values, but name checks cannot recognize every secret. Use supported credential references. A short change digest is not a confidentiality guarantee for low-entropy values.
- **An exposed policy service.** It has no independent API authentication in this deployment. Anyone reaching its mutation endpoints can affect learning. Keep its service network private and its environment separate from provider/admin secrets.
- **Provider or auxiliary-service compromise.** Content sent to another service is subject to that service's boundary.
- **Perfect content classification.** Native rules, optional classifiers and external services can miss harmful content or refuse benign content. Whole-response checks also have different coverage on buffered and live streaming paths.
- **Universal recovery or availability.** A counter loss, unavailable authoritative identity store or unverifiable spend cap can correctly refuse work. Do not disable those controls to make health look green.

Read [deployment](how-to/deploy.md), [guardrail design](design/guardrails.md), [policy service design](design/policy-service.md) and [known limitations](limitations.md) alongside this page. Report vulnerabilities through the repository's private security-reporting instructions; do not include credentials or private prompts in public issues.
