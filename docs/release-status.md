# Pointsman v1.0.1

**Release channel:** obtain the checksummed v1.0.1 installer and the current deployment documentation from the [GitHub release](https://github.com/srinivas-reddy-gouru/pointsman/releases/tag/v1.0.1). Runtime images are pinned by digest. The website source and development archive remain private.

Pointsman provides a Chat Completions gateway with virtual keys, hierarchical spending controls, durable request accounting, routing, caching and an operator dashboard.

## Release artifacts

The supported installation uses the 11 images identified by `ARTIFACT-PINS.json` and `PUBLICATION-DIGESTS.json`. Source companions are identified by `COMPANION-DIGESTS.json`; package contents and source identities are in `RELEASE-IDENTITY.json`.

The v1.0.1 gateway adds shared-state administration/session revocation, stricter management access, separate metrics authentication and HTTPS protections. The dashboard and backing-store library updates are separately scanned and tested. These changes are not the byte-identical 24-hour-qualified build. Use the release digests: a later source rebuild is not guaranteed bit-identical.

RedisInsight is not distributed with this release. The distribution version is v1.0.1; the previous v1.0.0 tag remains an earlier source identity.

## What v1 supports

- **API:** the documented Chat Completions subset (`docs/reference/compatibility.md`),
  synchronous and streaming, including client cancellation. Tool calling and image
  input are on the OpenAI-compatible paths only. There is no embeddings endpoint.
- **Tenancy and keys:** virtual keys hashed with a pepper; a scope tree for
  organisations, workspaces and keys; admin accounts.
- **Spend control:** hierarchical budgets and rate limits held in a shared counter
  Redis; reservations before sending; fail-closed when the counter store cannot be
  trusted; manual attestation after counter loss.
- **Durable accounting:** a per-replica usage journal; transaction-first settlement;
  per-attempt provider records labelled OBSERVED, ESTIMATED, UNKNOWN or NOT_SENT;
  reconciliation after interruption.
- **Routing:** explicit model resolution, five static strategies, a fallback ladder
  and provider health. Weighted-random is the default.
- **Caching:** a tenant-scoped in-process exact cache and a Redis vector cache, using
  the MiniLM embedder with a lexical verifier.
- **Deployment:** the two-replica Compose deployment (`docs/multi-instance.md`) rendered
  from the release profiles, behind an HAProxy ingress with readiness checks and no
  replay of ambiguous sends.
- **Operations:** the dashboard, Prometheus metrics, Grafana dashboards and alert
  rules, and optional tracing through the OTel collector and Tempo.

**Stable and opt-in:** cost-only and balanced Thompson bandit routing. Weighted-random remains the default. The qualification below exercised both objectives for routing, accounting and latency; it does not establish a general cost or answer-quality advantage.

**Experimental and opt-in:** LinTS, quality-guarded routing, judges, cascades and the Jev classifier.

## Qualification

The v1 qualification is a 24-hour stage of two gateway replicas behind the release
proxy, on one host, against simulated providers. The run passed its acceptance checks.

| Measure | Result |
|---|---|
| Duration and rate | 24.05 hours at 50 requests a second in total |
| Requests | 4,326,001 |
| Provider attempts | 3,677,111, all OBSERVED; 0 UNKNOWN |
| Accounting | Reconciled: no violation and no unexplained outcome; ledger spend equals attempt cost |
| Latency | Every cohort within its bound in every window |
| Memory | Peak 1,540.5 and 1,571.8 MiB per replica, against a 2,048 MiB policy inside a 2,560 MiB limit |

Also passed, each twice: the full gateway suite (4,153 tests) and the packaged
smoke, multi-instance, learner, PostgreSQL, monitoring and documentation checks. A
real-provider smoke made 12 generation calls. The refreshed dashboard passed its own
static, scan and packaged deployment checks; see [SECURITY-REVIEW-v1.0.0](security-review.md).

**Not established by the qualification:** high availability, two-replica fault
recovery under endurance, real-provider billing, cancelled long streams, and any
rate above 50 requests a second on the qualification host.

## Known issues

The full list is in [KNOWN-ISSUES-v1.0.0](limitations.md). The most important:

- **Cancelled streams** are charged an estimate; real-provider billing for them is not
  established.
- **Semantic-cache command timeouts** occurred at about 94 lookups and 86 stores per
  million L2 operations in the 24-hour stage, 21 to 39 times the earlier
  single-gateway rate. They were correlated across both replicas, consistent with a
  shared trigger; the cause is not established. No correctness failure was observed.
- **Counter Redis restarts** refuse budgeted traffic until an operator attests the
  held budgets.
- **First concurrent use of a tenant budget** can return a retryable
  `503 budget_recovering` for about a second.

## Security

The eleven distributed runtime images are scanned by exact digest. The v1.0.1 security update repairs dashboard and backing-store library findings. Remaining Spring, gosu and signed Grafana plugin findings retain configuration-specific assessments; these are not claims that the dependencies have been patched. See the versioned security report and SBOMs included with the release.

## Install, upgrade and roll back

- **Guided install:** the [one-command installer](tutorial/README.md) wraps the pinned release bundle. Validation results must identify the installer executable and package hashes, registry access mode and fresh-engine evidence. Authenticated fresh-install checks cover simulated requests, streaming, cancellation, durable accounting and stop/start with reviewed budget-trust recovery; they do not establish anonymous download availability. Public-download verification remains a separate release gate.
- **Manual install:** the self-contained deployment bundle remains available through the [manual deployment procedure](how-to/deploy.md#manual-bundle-installation). Its earlier fresh-install validations are separate from the guided installer checks.
- **Restart and recovery:** use the [same-installation commands and budget-trust checklist](tutorial/README.md#5-stop-restart-or-recover-the-same-installation). Service readiness alone does not reopen fenced budgets.
- **No upgrade from v0.x:** v1 is the initial supported installation.
- **No in-place downgrade:** roll back by restoring a verified stopped-write backup,
  then attesting budgets.

## Licence

Pointsman is Apache 2.0. The release images contain third-party software under its own licences.
Each published image has a companion, the exact references in `COMPANION-DIGESTS.json`, beside it in the same registry
repository: `NOTICE.md` lists every component with its licence, `LICENSES/` holds the licence and notice
texts, `MODIFICATIONS/` records what Pointsman changed in upstream build inputs, and `SOURCES/` holds the
source archives the licences require, each verified against its publisher's checksum, signature or
recorded hash. [THIRD-PARTY-NOTICES](third-party-notices.md) summarises them, and `pointsman-v1.0.0-third-party-licenses.tar.gz`
holds every image's notice, licence texts and the component map. This is an engineering record, not a
legal certification.

- **Redis 8.10.3 and its modules** (the cache store) are redistributed under the AGPLv3 option of Redis's
  three licences; the companion carries the complete source, including the Rust crates the modules compile in.
- **Redis 7.4.12** (the counter store) is offered by Redis under RSALv2 or SSPLv1; the counter image's
  companion `NOTICE.md` states the option under which it is redistributed.
- **AGPLv3 components** (Grafana, its bundled plugins, Tempo) come with their corresponding source.
