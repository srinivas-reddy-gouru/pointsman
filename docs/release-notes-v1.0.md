# Pointsman v1.0.0 release notes

Prepared 23 November 2026. These notes describe the v1.0.0 release. Nothing is published
until the owner creates the `v1.0.0` tag and publishes the images and assets; this file
does not do that by itself.

Pointsman is an open-source Java gateway for the OpenAI Chat Completions API, with virtual
keys, tenant budgets, explicit model resolution, routing, exact and semantic caching,
durable usage accounting and an operator dashboard. v1.0.0 is the first supported release.

## Release identity

| Item | Value |
|---|---|
| Qualified source | Commit `e5566afad1fec434a9e1159f86a3c719d5fb6d54`, tree `e3ec6774af524cdb2406d01646c88a31bf25a5d9` |
| Release commit | The commit that carries these notes. It changes documentation and the dashboard build recipe only; every gateway, learner, dashboard application and Compose file is identical to the qualified source. |
| Gateway JAR | sha256 `f5bb77c4b4a8ea734a7f22d60c8582f8ca2b092e79c8e968cc20a02f40f3d695`, inside the gateway image |
| Java runtime | Temurin 21.0.13.1+2 on UBI 10, with `-XX:-UseBASE64Intrinsics` |
| Framework | Spring Boot 3.5.16, Spring AI 1.1.8 |

### Images

Eleven Linux amd64 images are published. Each value is the digest of the image's OCI index,
which Docker's containerd image store also reports as the image ID. Pull and deploy by these
digests; a tag is not an accepted identity. The platform-manifest and configuration digests
are different values; the release's `PUBLICATION-DIGESTS.json` lists all three for each image.
Each image is published with a source and licence companion, `pointsman-<name>:v1.0.0-source`,
holding its notices, licence texts, Pointsman's modifications and the source archives its
licences require; see [licence](#licence).

| Image | Image ID (OCI index digest) |
|---|---|
| gateway | `sha256:1394c048634bf8ec7ed27b301220d2ba0e961ab93b4fc98fd58906ee1ef5f0f8` |
| policy-service | `sha256:cf5b8574a257966df8d8b28fc8eaf79c57f994a7299cb1f312fe8d46a3e7e060` |
| dashboard | `sha256:c3bfa2c9b6db814dda9b867af5a11d2f0b361e4a5dcbab6e2ab774b497a428fa` |
| proxy | `sha256:ae699b2a27e223044552a74f763f7327b0a530ae2e256123b5f5b199b0ac27ad` |
| postgres | `sha256:1ede00fe8b00e04f1e3fe97fe3f1d6e99754bb25f56ef15405066e56419cd1e5` |
| redis-counter (Redis 7.4.12) | `sha256:767df94c2968146d48669cc35ce38702843a4a0832ce22878f3de5db29d65083` |
| redis-stack, the cache (Redis 8.10.3) | `sha256:7544e6b51c2ecd5a7e235074684253cdc6404a60b9b328057e787290e63f8fb3` |
| prometheus | `sha256:ba3a1be7248567d511b2ba8b33f024bf5b5bd60cac449466b9ae6fee0e7cbdc0` |
| otel-collector | `sha256:8f68ec98586a7f4499cd6742434c42dcad605532ba3399c7d1a77c4b9fb73b20` |
| tempo | `sha256:677126e67aacbee89a7148a121083e708b0c1b52fe0e342646119a3aae42d81a` |
| grafana | `sha256:490728107dd135d98e5b00c53ff4a8a90fe0f6e0da4637836dcb26f8f2e134a1` |

**Dashboard refresh.** The dashboard image above replaces the earlier release-review
image `sha256:a0326083...` by one layer that upgrades `libxml2` from 2.13.9-r2 to
2.13.9-r3 (CVE-2026-86144). The package diff is that one package. The filesystem
diff is three files: the library, apk's package database and apk's log. The served
assets, nginx and its configuration are byte-identical. The dashboard was not part
of the 24-hour qualification stage, so the refresh does not touch its evidence.

**Gateway: a packaging-only change after qualification.** The published gateway image is the
endurance-tested image `sha256:a4c11a1ea6cb314132c3b5115e8dd3401a5b737261e828a3f0d58b2dd53b105d` plus one layer that adds Red Hat's UBI EULA at
`/licenses/EULA_Red_Hat_Universal_Base_Image_English_20190422.pdf`, which the EULA asks every
distribution of a UBI-based image to include. Checked twice: the filesystem differs by that one
file; the JAR, every shared library, the RPM database, the entrypoint, environment, user and
configuration are identical; vulnerability findings, package lists and the secret scan are
identical on the same scanner database. The release deployment guide was run twice with this
image. The 24-hour stage ran `a4c11a1e`; this digest did not run for 24 hours.

**Not published: the development RedisInsight image** (`sha256:90e503ee...`). It is not part
of the release deployment; only the development and minimal Compose files use it, and they
build it locally from `docker/redisinsight`. Its web interface bundles Redis UI packages whose
npm metadata declares no licence (`UNLICENSED`). Pointsman's right to redistribute it was not
established, so it is not redistributed.

A source build from `docker/*.Dockerfile` is not guaranteed bit-identical to these
images. Use the digests.

## What v1 supports

- **API:** the documented [Chat Completions subset](reference/compatibility.md),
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
- **Deployment:** the [two-replica Compose deployment](multi-instance.md) rendered
  from the release profiles, behind an HAProxy ingress with readiness checks and no
  replay of ambiguous sends.
- **Operations:** the dashboard, Prometheus metrics, Grafana dashboards and alert
  rules, and optional tracing through the OTel collector and Tempo.

**Experimental and opt-in, outside the qualified claim:** adaptive cost and balanced
routing, LinTS and the learner, quality-guarded routing, judges and cascades, and the
Jev classifier.

## Qualification

The v1 qualification is a 24-hour stage of two gateway replicas behind the release
proxy, on one host, against simulated providers. It was accepted on 23 November 2026.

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
static, scan and packaged deployment checks; see [security](security.md).

**Not established by the qualification:** high availability, two-replica fault
recovery under endurance, real-provider billing, cancelled long streams, and any
rate above 50 requests a second on the qualification host.

## Known issues

The full list is in [known issues](known-issues.md#v100-limitations). The most important:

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

The twelve built images, the eleven published ones and the development RedisInsight image,
were re-scanned on 23 November 2026 with a database updated that day. 106 scanner occurrences remain, in gateway (4), postgres (61), redisinsight (1)
and grafana (40), each with an assessment bound to its exact artifact. The refreshed
dashboard has none. No secrets were found in any image. This is not a
zero-vulnerability claim; see [security posture](security.md).

## Install, upgrade and roll back

- **Install:** follow the [deployment guide](how-to/deploy.md) and the
  [multi-instance guide](multi-instance.md) with the image digests above. The release's
  deployment guide was followed end to end on 24 November 2026 in a fresh workspace with fresh
  volumes on the qualification host: images pulled by digest from a registry and verified,
  first-boot model download, both replicas, proxy, stores, dashboard login, synchronous,
  streamed and cancelled requests with settled accounting, and the backup, restore and
  attestation sequence. The provider was simulated and the registry was local.
- **No upgrade from v0.x:** v1 is the initial supported installation.
- **No in-place downgrade:** roll back by restoring a verified stopped-write backup,
  then attesting budgets.

## Licence

Pointsman is Apache 2.0. The release images contain third-party software under its own
licences. Each published image has a companion, `pointsman-<name>:v1.0.0-source`, published
beside it in the same registry repository: its `NOTICE.md` lists every component with its
licence, `LICENSES/` holds the licence and notice texts, `MODIFICATIONS/` records what Pointsman
changed in upstream build inputs, and `SOURCES/` holds the source archives the licences require,
each verified against its publisher's checksum, signature or recorded hash. The release's
`THIRD-PARTY-NOTICES.md` and licence bundle summarise them. This is an engineering record, not a
legal certification.

- **Redis 8.10.3 and its modules** (the cache store) are redistributed under the AGPLv3 option of
  Redis's three licences; the companion carries the complete source, including the Rust crates
  the modules compile in.
- **Redis 7.4.12** (the counter store) is offered by Redis under RSALv2 or SSPLv1; the counter
  image's companion `NOTICE.md` states the option under which it is redistributed.
- **AGPLv3 components** (Grafana, its bundled plugins, Tempo) come with their corresponding source:
  upstream source at the built commits, every compiled Go module, the frontend npm packages and
  Pointsman's build inputs.

# Earlier drafts

The sections below are the 20 November draft and the October release-candidate notes,
kept for history. They are not current.

## v1 release successor - draft, 20 November 2026

Publication is pending. The accepted v22q candidate and the modified release
successor are distinct artifacts. See launch status.

Changes in the unpublished successor:
- Bound synchronous reads for the built-in Anthropic and Ollama adapters, using
  the existing provider-row override and configured default. Streaming deadlines
  and durable accounting semantics are unchanged by this patch.
- An explicit qualified Compose overlay, leaving evaluation defaults intact.
- Read-only Capacity Advisor in the dashboard and offline CLI, with 42 source-bound control explanations, workload assumptions, verified
  paired-measurement ingestion, and reversible draft configuration proposals.
  A separately invoked Linux recipe supports bounded simulated-provider checks;
  it does not infer maximum RPS or automatically tune a deployment.
- Jackson and OpenTelemetry security updates, and a patched Java runtime for the
  release image. Final vulnerability findings and runtime-impact checks are
  tracked separately; no clean-security claim is made yet.
- Remove the unused transitive MCP SDK, with classpath regression tests.
- Provide a two-replica deployment renderer with private journals, shared budget
  authority, active health checks, no proxy request replay and per-replica monitoring.
  The bounded pair and real-provider smoke results are in the
  validation record (historical internal reference omitted).
- Update proxy OpenSSL packages and retain all remaining security findings.
- Updated retry, settlement, single-disk and qualification documentation.

The sections below preserve the earlier candidate's release-note history.

## Pointsman v1.0 — local release candidate

Prepared 28 October 2026. Qualification is complete locally; this is not an announcement
of a published tag, container registry image, or public deployment.

Pointsman provides the documented Chat Completions subset with virtual keys, tenant
controls, hierarchical budgets, explicit model resolution, routing, exact/semantic
caching, usage investigation and the integrated operator dashboard. The supported
deployment is the single-instance v1 Compose profile; routing defaults to weighted-random.

The candidate includes serving-usage trust repairs, model-row generation controls,
configuration lifecycle and dashboard integration. Two matching gateway suites,
final packaged checks, targeted hardening, and the 12h/24h frozen campaign underpin
the final qualification record (historical internal reference omitted).
The register has 113 accepted cases and 10 owner-approved exclusions.

The 24-hour stage completed 4,320,000 measured attempts at 50 RPS with exact accounting,
all 12 adaptive and 14 resource rules passing, and owned cleanup. Cache lookup/store
timeouts occurred and are disclosed in the record; this is not a zero-error claim.
The original failed fault-chain receipt and non-governing diagnostic failures remain
preserved. No new paid provider calls were made for final qualification.

### Try and operate

- [Mock-provider walkthrough](tutorial/mock-provider.md): existing local fixtures; no real provider credential needed.
- [Real-provider quickstart](tutorial/README.md): explicitly makes billable provider requests.
- [API compatibility](reference/compatibility.md) and [configuration](how-to/configure-pointsman.md).
- [Deployment, backup, restore and rollback](how-to/deploy.md).
- [Known issues](known-issues.md) and current launch status.
- [Illustrated dashboard tour](tutorial/dashboard.md), refreshed from the qualified
  dashboard source on 28 October. Images show isolated sample data, not run evidence.

Build from the exact source recorded in the handoff and use its pinned identities.
Before exposing an installation, set deployment secrets, preserve the pepper, secure
network access, and follow the v1 deployment guide. The development quickstart is an
evaluation setup. Existing pre-release installations need a verified stopped-write
backup; no in-place database downgrade or zero-downtime upgrade is promised.

### Experimental features and non-claims

Adaptive cost/balanced routing, LinTS, quality-guarded policies, judges/cascades and
Jev are opt-in experimental. Experimental status does not waive financial or tenant
safety. O2 did not establish adaptive advantage or quality-preserving savings.
There is no claim of universal compatibility, LiteLLM superiority, provider-invoice
accuracy, multi-instance HA, or capacity beyond the controlled 50-RPS profile.

Publishing the repository changes, tag, images and announcement, and retiring the
qualification server, each remain owner decisions outside this local handoff.
