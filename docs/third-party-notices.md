# Pointsman v1.0.0: third-party notices and source

Pointsman's own code is licensed under the Apache License 2.0; see `LICENSE` in the repository. The eleven published
release images also contain third-party software under its own licences. This file summarises that software, under which
licences it is redistributed, what Pointsman changed, and where the licence texts and source are. It is an engineering
record built from the exact images and verified upstream files, not a legal certification.

## Where everything is

| What | Where |
|---|---|
| Per image: every component, its licence and its notices | The image's companion, `<registry>/pointsman-<name>:v1.0.0-source`, file `NOTICE.md`, with the texts under `LICENSES/` |
| Source archives the licences require | The same companion, under `SOURCES/` |
| What Pointsman changed in upstream build inputs | The same companion, under `MODIFICATIONS/`, as diffs against the upstream files |
| Every image's notice, licence texts and the full component-to-image-to-source map with hashes | `pointsman-v1.0.0-third-party-licenses.tar.gz` (this release), file `COMPONENT-MAP.json` |
| Package inventories | `sbom/<image>.cdx.json` |
| Pointsman source: the files the images are built from, including every build recipe, pin and lock (`docker/`) | Every companion, under `SOURCES/pointsman/`: an archive of the `v1.0.0` tag's files restricted to the image build inputs, with `BUILD-INPUTS.json` listing each file's git blob id and sha256 |

A companion is an OCI image with no program in it, published beside the unchanged release image in the same registry
repository. Extract it with `docker create` and `docker cp`, or any OCI client. Its `MANIFEST.json` lists every file with
its sha256; `COMPANION-DIGESTS.json` in this release gives each companion's manifest digest.

## How the licences were established

Every statement below comes from a file of the exact version that ships: a licence or copyright file installed in the
image; the licence file of the exact upstream source archive, Go module, npm package or Java artifact; a package
database record in the image; or a licence declared in the artifact's own metadata. No licence is stated from general
knowledge. The source archives were each verified before inclusion:

| Kind | Count | Verified against |
|---|---|---|
| Alpine packages (aports at the recorded commit, plus upstream sources) | 102 source sets | the image's apk database commit and version, and the APKBUILD's sha512 sums |
| UBI 10 source RPMs (gateway) | 119 | the sha256 in Red Hat's UBI 10 source repository metadata |
| Debian source packages (Tempo) | 5 | the Debian snapshot archive and each `.dsc` |
| Go modules compiled into the binaries | 1,862 | Go's checksum database, and the go.sum hash each binary embeds |
| npm packages pinned by the lockfiles of the published JavaScript (Grafana and its plugins, the Prometheus UI, the Pointsman console) | 5,568 | the lockfile integrity, or the registry's integrity for that version |
| Java libraries in the gateway JAR | 207 | each JAR's sha1 equal to Maven Central's; sources JARs for EPL and LGPL libraries |
| Rust crates in the Redis 8 modules | 390 | the Cargo.lock checksums (379) or the locked git commit (11) |
| Named upstream sources | Redis, PostgreSQL, HAProxy, Temurin, BusyBox, Buildroot, uClibc-ng, glibc, GCC, Go and others | the publisher's checksum or signature where one exists, otherwise the hash recorded in the image's own build history or pins |

## Per image

| Image | Principal software and licences | Pointsman changes | Source in the companion |
|---|---|---|---|
| gateway | Pointsman (Apache-2.0); Eclipse Temurin JRE 21.0.13.1+2 (GPL-2.0 with Classpath exception); UBI 10 Minimal, 155 RPMs under their own licences and the Red Hat UBI EULA, which the image carries at `/licenses/`; 207 Java libraries (mostly Apache-2.0; EPL-2.0 and LGPL-2.1 for AspectJ, Jakarta APIs, Logback, JNA and Hibernate ORM); ONNX Runtime 1.20.0 (MIT, with its third-party notices); all-MiniLM-L6-v2 model (Apache-2.0) | Pointsman code; MiniLM `tokenizer.json` truncation length 128 to 512; one layer adding the UBI EULA to the endurance-tested image (both in `MODIFICATIONS/`) | Temurin source and its build scripts; the 119 UBI source RPMs; sources JARs for the EPL and LGPL libraries; the Pointsman build inputs at the tag |
| policy-service | Pointsman learner (Apache-2.0); CPython 3.12.16 (PSF); Python packages with their installed licence files; psycopg2 (LGPL-3.0-or-later with an OpenSSL linking exception); GCC runtime libraries bundled in wheels (GPL-3.0-or-later with the GCC runtime exception); Alpine packages | Pointsman code | Alpine sources; psycopg2 source; for the libraries bundled in wheels, their exact recipes: Alpine GCC 14.2.0-r6 and keyutils 1.6.3-r4 at their aports commits, musl-cross-make and rust-musl-cross for GCC 12.4.0, with the GNU-signed GCC sources |
| dashboard | Pointsman console (Apache-2.0) and the npm packages it bundles; nginx and njs (BSD-2-Clause); Alpine packages | Pointsman code; `libxml2` 2.13.9-r3 | Alpine sources; the Pointsman build inputs at the tag |
| proxy | HAProxy 3.2.27 (GPL-2.0-or-later with LGPL headers and an OpenSSL exemption); Alpine packages | OpenSSL package updates | HAProxy source; Alpine sources |
| postgres | PostgreSQL 16.16 (PostgreSQL License); gosu 1.20 (Apache-2.0); Alpine packages | OS package updates | PostgreSQL source (hash equal to the image's `PG_SHA256`); gosu and its Go modules; Alpine sources |
| redis-counter | Redis 7.4.12, redistributed under **SSPLv1** (Redis offers RSALv2 or SSPLv1); Alpine packages | OS package updates; Redis unmodified | Redis 7.4.12 source (the archive the base image built from, by its recorded hash); Alpine sources. The companion's `NOTICE.md` records the election and its scope. |
| redis-stack | Redis 8.10.3 with RediSearch, RedisJSON, RedisTimeSeries, RedisBloom and vector sets, redistributed under **AGPLv3** (one of Redis's three offered licences); Alpine packages | OS package updates; Redis unmodified | `redis-full` 8.10.3 source with the module sources, by the base image's recorded hash; the 390 Rust crates; Alpine sources |
| prometheus | Prometheus 3.16.0 (Apache-2.0) and the npm packages of its web UI; BusyBox 1.38.0 (GPL-2.0) statically linked with uClibc-ng 1.0.59 (LGPL-2.1-or-later); CA and time-zone data from Debian | Rebuilt with updated Go dependencies (`MODIFICATIONS/go.mod.diff`, `go.sum.diff`) | Prometheus source; its Go modules; BusyBox, uClibc-ng and Buildroot sources and the docker-library recipe whose built layer equals the image's base layer; Debian ca-certificates source |
| otel-collector | OpenTelemetry Collector Contrib 0.165.0 (Apache-2.0); embedded eBPF programs licensed Dual MIT/GPL, Dual BSD/GPL or GPL | Rebuilt with updated Go dependencies | Collector releases source; OBI v0.15.2 generated source; every compiled Go module, including the ebpf-profiler GPL-2.0 C sources |
| tempo | Grafana Tempo 3.1.1 (**AGPL-3.0**); Debian base packages | Rebuilt with updated Go dependencies (`MODIFICATIONS/`) | Tempo source at the built commit; every compiled Go module; the Go toolchain source; the 5 Debian source packages |
| grafana | Grafana 13.3.1 (**AGPL-3.0**) and its frontend; 15 bundled Grafana-signed plugins (AGPL-3.0, and Apache-2.0 for CloudWatch); glibc 2.40 compatibility libraries (LGPL-2.1-or-later); Alpine packages | Rebuilt with updated Go dependencies; 14 plugins replaced by newer signed releases and some bundled plugins removed | Grafana source at the built commit; every compiled Go module of the server and the plugins; each plugin's source at the commit its binary records; the npm packages the frontend and plugin lockfiles pin; glibc 2.40 (GNU-signed) and its builder recipe; Alpine sources |

**Not published:** the development RedisInsight image. Only the development and minimal Compose files use it, and they
build it locally. Its web interface bundles Redis UI packages whose npm metadata declares no licence (`UNLICENSED`). Pointsman's right to redistribute it was not established.

**Grafana plugin signatures.** All 15 bundled plugins carry Grafana-signed manifests. On the release image each manifest
verifies against the public key Grafana 13.3.1 embeds, every listed file hash matches, no file is unlisted, and Grafana
itself reported all 15 as `valid` at runtime on a fresh installation. The recipe's `packages.json` records
`signature_verified: false` for each plugin: that field records that the build recipe left verification to Grafana at
runtime, and it is kept as written.

## Getting the source

For an image you received, `<registry>/pointsman-<name>@<index digest>`, the source and licences are in its companion:

```bash
docker pull <registry>/pointsman-<name>:v1.0.0-source
docker create --name pointsman-<name>-source <registry>/pointsman-<name>:v1.0.0-source /none
docker cp pointsman-<name>-source:/ ./pointsman-<name>-source
docker rm pointsman-<name>-source
```

Check the pulled companion's manifest digest against `COMPANION-DIGESTS.json` and the files against its `MANIFEST.json`.

## Limits of this record

- **Bundled-library lineage is established by hash.** The GCC 14.2.0 runtime libraries in the Python wheels are byte-identical in
  origin to Alpine 3.22's GCC 14.2.0-r6 packages, the bundled `libkeyutils` to Alpine 3.22's keyutils 1.6.3-r4, and the GCC
  12.4.0 `libgcc_s` to the rust-musl-cross toolchain built with musl-cross-make. Each recipe and its patches are included at the
  exact commits.
- **glibc builder.** Grafana's glibc 2.40 is unpatched upstream glibc built by the `sgerrand/glibc-builder` script. The two
  script versions that could have run differ only in `make` parallelism, with identical configure flags; both are included.
  The builder image digest Grafana used is not recorded.
- **Prometheus base data files** came from a Debian 13 image whose package revisions are not recorded; the CA bundle is
  byte-identical to Debian's ca-certificates 20250419, whose source is included, and the time-zone data is public domain.
- **Permissively licensed upstream programs** whose licences impose no source duty (for example nginx, CPython and Node
  packages under MIT) are covered by their licence texts; their source is not mirrored.
