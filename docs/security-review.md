# Pointsman v1.0.1 security update

The 27 November update is bound to the runtime pins and SBOMs in its deployment bundle. It includes administration/session, endpoint, HTTPS and browser fixes, plus updates to dashboard and backing-store libraries. Its final scan and paired installation results accompany the release. The report below records the prior v1.0.0 assessment and must not be read as a current scan date or a qualification of the new artifacts.

# Pointsman v1.0.0: security scan of the release images

Scanned 23 November 2026. This is not a zero-vulnerability claim and not a blanket risk
acceptance. Each assessment below holds only within its exact artifact, feature set and
configuration.

## Outcome

| Item | Result |
|---|---|
| Images | All 12 built images, by digest: the 11 published ones (`ARTIFACT-PINS.json`) and the development RedisInsight image, which is not published |
| Gateway | The published gateway `1394c048` is the scanned `a4c11a1e` plus the UBI EULA file. Rescanned on 24 November with the same database: identical findings, package lists and no secrets |
| Vulnerability occurrences | 106, in gateway (4), postgres (61), redisinsight (1) and grafana (40); none in the other 8 images |
| Secrets | None found in any image |
| Suppression | No ignore file, severity downgrade or filtered result |

## Method

| Item | Value |
|---|---|
| Scanner | trivy 0.76.2 |
| Vulnerability database | Version 2, updated 2026-11-23T13:07:53Z; Java database updated 2026-11-23T00:59:57Z |
| Pairing | Every vulnerability scan ran twice; both runs gave identical results for every image |
| Coverage | Each image's scanned package count equals its SBOM in this release |
| Transport | The Docker image store for most images; for redisinsight, prometheus, otel-collector, tempo and grafana, the root filesystem of a created, never-started, network-less container. The image transport could not read one redisinsight layer, so that image was scanned the second way. |

## Results by image

| Image | Occurrences | Disposition |
|---|---:|---|
| gateway | 4 | Spring Framework occurrences whose application prerequisites (the affected XSLT views, SSE view fragments and WebFlux functional routes) are absent from this exact JAR and configuration, confirmed by two runtime inventories. Spring 6.2.19 itself is not patched; extensions or configuration changes void the assessment. |
| policy-service | 0 | |
| dashboard | 0 | Rebuilt for CVE-2026-86144; see below |
| proxy | 0 | |
| postgres | 61 | `gosu` occurrences, with an assessment of the exact binary's affected functions |
| redis-counter | 0 | |
| redis-stack | 0 | |
| redisinsight | 1 | A `file-type` occurrence, with a tested exact backport |
| prometheus | 0 | |
| otel-collector | 0 | |
| tempo | 0 | |
| grafana | 40 | Signed-plugin occurrences: 35 with absent source or prerequisites, 5 limited to Grafana internal tracing, which is disabled |
| **Total** | **106** | |

Do not enable the features these assessments rely on being absent, such as Grafana
internal tracing, unsigned plugins or the affected Spring views and routes.

## Dashboard image refresh: CVE-2026-86144

| Field | Value |
|---|---|
| Finding | `libxml2` 2.13.9-r2 in the earlier dashboard image, HIGH (NVD CVSS 3.1 7.8, local vector), fixed in 2.13.9-r3 |
| Defect | XInclude processing does not pass on the caller's parse flags, such as no-network |
| Reachability before the fix | Not loaded: only the optional XSLT and njs nginx modules link `libxml2`, and the shipped configuration loads neither |
| Action | The dashboard was rebuilt anyway, as one layer on the earlier image: `apk upgrade --no-cache libxml2`, then the apk index cache removed |
| Package diff | `libxml2` 2.13.9-r2 to 2.13.9-r3; nothing else among 71 packages |
| Filesystem diff | Three files: `/usr/lib/libxml2.so.2.13.9`, `/lib/apk/db/installed`, `/var/log/apk.log` |
| Unchanged | The 33 served assets, nginx, its configuration and the image configuration |
| Rescan | The earlier image shows exactly this one finding and the rebuilt image none, with the same database; paired scans identical; secret scan clean |
| Runtime check | Twice, in a fresh two-replica release stack: all assets byte-identical, `libxml2` absent from every nginx process's memory, same-origin admin login and session through the dashboard, synchronous and streamed requests through its proxy, zero UNKNOWN provider attempts |

The dashboard build recipe, carried in each companion's build inputs, now refuses a base whose `libxml2` predates 2.13.9-r3.

## What this scan does not cover

- Vulnerabilities disclosed after 2026-11-23T13:07Z.
- Source review, fuzzing or penetration testing.
- Licence review of the redistributed third-party software; see [THIRD-PARTY-NOTICES](third-party-notices.md).
