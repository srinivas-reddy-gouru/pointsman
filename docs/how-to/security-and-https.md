# Secure access and HTTPS

This page describes the local security update being validated before publication.
The existing release downloads do not acquire these changes automatically. Use the
newly reviewed image and deployment digests when that update is released; do not
replace a pinned image behind an existing tag.

## Keep the public boundary small

Publish the HTTPS dashboard/API front door. Keep gateway replica ports, PostgreSQL,
Redis, the policy service, Prometheus and Grafana on the private deployment network.
The local installer binds its HTTP ports to loopback for first use. That is useful
on your own computer or through an SSH tunnel; it is not an Internet-facing TLS
configuration. Administrator Basic authentication and provider/API keys must never
be sent over an untrusted cleartext connection.

The default anonymous surfaces are the login page and login endpoint, static
assets, and minimal health/readiness/liveness status. A health response contains
status rather than component details. Application operations require a virtual
API key or a control-plane identity, according to their route. An inference API
key cannot log in as an administrator, and an administrator browser session cannot
act as an inference key.

## HTTPS with the dashboard proxy

`docker/dashboard-https.conf` terminates TLS and serves the dashboard and API from
one origin. It redirects HTTP to HTTPS, permits TLS 1.2/1.3, disables TLS session
tickets, and sends HSTS. The API proxy streams chunks without response buffering;
the release HAProxy retains zero automatic retries. Neither proxy may replay an
ambiguous provider request.

Before starting the HTTPS profile:

1. Obtain a certificate for your actual hostname. Store `fullchain.pem` and
   `privkey.pem` outside the repository, with the private key readable only by the
   operator and the TLS service. Never commit either file or an environment file.
2. Set `POINTSMAN_TLS_CERT_FILE` and `POINTSMAN_TLS_KEY_FILE` to the absolute paths.
   Use a certificate trusted by your clients. A private CA is appropriate only
   when you install that CA in those clients; disabling certificate verification
   is not an installation step.
3. Give the TLS dashboard and release proxy stable addresses on your dedicated
   Docker network. Set `POINTSMAN_TRUSTED_PROXY_REGEX` to match **only those proxy
   addresses**, with dots escaped and an anchored expression. For example, with
   deliberately allocated addresses `10.42.0.10` and `10.42.0.11`, use
   `^10\.42\.0\.(10|11)$`. Do not copy these addresses without checking your host's
   networks. Do not set the expression to `.*` or trust Internet clients.
4. Apply `docker/docker-compose.https.yml` when resolving the deployment, before
   rendering the two replicas. The overlay enables Spring's `https` profile on
   the gateways and mounts the TLS configuration on the dashboard. After the
   renderer replaces the original gateway with the release proxy, assign that
   proxy the planned stable address. The replicas need distinct addresses; never
   copy one static gateway address into both. Keep the proxy's cleartext host
   port bound to loopback and publish only the dashboard's ports 80 and 443.
5. Inspect the resolved Compose file privately before starting it. It contains
   secrets. Confirm there are no host-published replica or backing-store ports,
   each replica has a distinct journal volume, both use the same account/counter
   authorities, and every image is the reviewed digest. Keep Compose output mode
   `0600`; do not paste it into an issue or terminal transcript.

The TLS dashboard discards incoming `Forwarded` and `X-Forwarded-Host` headers and
sets `X-Forwarded-Proto` from its own connection. Gateways honor it only from the
configured trusted proxy addresses. The HTTPS profile forces `Secure` cookies;
`JSESSIONID` is also `HttpOnly` and `SameSite=Strict`. TLS terminators outside this
layout need their own reviewed trust configuration; adding an arbitrary forwarded
header is not sufficient.

Verify your installation with a normal certificate-verifying client:

```sh
curl --fail --head https://gateway.example.com/login
curl --head http://gateway.example.com/login
```

The first should return the application and its security headers; the second must
redirect to HTTPS. In browser developer tools, confirm `JSESSIONID` is Secure,
HttpOnly and SameSite Strict after login. A successful page load alone does not
prove cookie or API protection. Test a streaming request through the same public
hostname and confirm chunks arrive progressively, without disabling TLS checks.

## Accounts, sessions and recovery

New and reset account passwords require at least 12 Unicode characters and no more
than 72 UTF-8 bytes, the bcrypt input limit. The installer requires at least 16
characters. The update rejects weak configured bootstrap passwords at startup.
Existing account passwords are not silently replaced: review existing accounts
and reset any weak password through the administrator API or dashboard.

Browser sessions remain local to their replica, so control-plane affinity is still
required. Every authenticated session request checks committed account, grant and
workspace-membership state in the shared database. Password resets, disablement,
role changes and membership revocation retire old sessions across both replicas.
Re-enabling an account does not revive its old cookie. A session made before this
update has no freshness stamp and must sign in again. If the database cannot
verify the session, the request returns a sanitized 503 rather than accepting stale
privileges. It can be retried after the database recovers.

If you lose the stores or restore an earlier snapshot, follow the budget recovery
procedure in the deployment guide. Never clear reservations, truncate a journal,
turn off durable accounting, or attest balances just to remove a recovery refusal.
The security update does not change that recovery boundary or streaming settlement.

## Metrics and debugging

Generate a separate random `POINTSMAN_METRICS_TOKEN` of at least 32 characters.
The installer generates it and keeps it in its private credential record. Prometheus
receives this token through its environment and writes a mode-0600 credentials file
inside its container. The scrape configuration reads that file. Never reuse a
provider key or administrator password for metrics.

The token authorizes only `GET /actuator/prometheus`. It cannot access admin routes,
inference or other actuator endpoints. An administrator can also inspect metrics
with its normal credentials over a trusted transport. Keep Prometheus itself
private: its query interface contains operational information.

The default exposed actuator set is `health,info,prometheus,metrics`; all but minimal
health require authentication. Environment mutation, refresh, heap dumps and logger
control are not exposed by default. The application does not launch a JDWP or remote
JMX listener. Do not add debug flags, verbose request-content logging or mutable
environment endpoints to the public profile. Application operators can change these
settings, so review the **effective** configuration, not only repository defaults.

## Browser protections and their limits

The dashboard sends a Content Security Policy restricting scripts and connections
to its own origin, forbidding objects, inline scripts, framing and external form
submission. Inline **styles** remain allowed for the existing UI components; this is
not permission for inline scripts. Bundled fonts and images may use data URLs;
that permission does not apply to scripts. It also sends `X-Frame-Options: DENY`,
`X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and restrictive
camera/microphone/geolocation permissions. React displays user-controlled names as
text. Keep that property when adding Markdown, rich text or HTML features.

Same-origin mutations require the CSRF token for cookie sessions. Cross-origin
control-plane mutations are refused, including requests from a different subdomain
that the browser labels `same-site`. There is no wildcard credentialed CORS policy.
Browser tests can demonstrate these protections for the exercised paths; they are
not a claim that every future component or arbitrary plugin is immune to XSS.

Run `python3 scripts/check_secret_files.py` before preparing public source. It
rejects tracked runtime environment files and key files, including files forced past
Git ignores. Combine it with the release's content and history secret scan: a file
name check cannot identify a secret embedded in ordinary source code.
