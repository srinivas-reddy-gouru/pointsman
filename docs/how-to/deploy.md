# Pointsman v1.0.0: deploy and roll back

**Availability:** public download access is pending verification. These instructions describe the prepared release bundle; they do not require development-repository access. Start with the [installation overview](../tutorial/README.md).

**First time using an AI gateway?** Read the [guided first-install journey](../tutorial/README.md#start-here-what-are-you-installing) before these commands. It explains the different keys, which machine to use, how to recognize success and how to interpret a failed step. The guided installer uses the pinned release bundle; check [release status](../release-status.md) for version-specific validation and download availability. Use its [one-command installation and restart instructions](../tutorial/README.md) when you have the installer package. This page is the advanced manual-bundle procedure. Do not apply its Compose commands or edit its example files inside an installer-managed installation.

## Manual bundle installation

This guide installs the qualified two-replica shape described in [SUPPORTED-TOPOLOGY-AND-SETTINGS](../supported-topology.md) from the exact
release artifacts, using only the files in this deployment bundle. Run every command from the bundle's top directory,
`pointsman-v1.0.0-deploy/`; `README.md` there says how to get and check the bundle. `docs/multi-instance.md` explains the
two-replica design.

**Validation.** The operational commands below were exercised twice in fresh installations from the preceding deployment bundle. This documentation revision retains those commands and runtime files. Those installations used a local registry and simulated providers; they do not establish real-provider billing or production behavior.

## 0. Before you start

- **Host:** Linux amd64, with CPUs that support x86-64-v2 (Tempo needs it), and Docker with Compose v2.
- **Docker image store:** the commands below as written need Docker's **containerd image store**, where an image's ID is
  its OCI index digest. On the classic store, use the alternatives marked *classic store*. The deployment was exercised on
  the containerd store; on the classic store only the pull and the verifier were exercised, in a clean daemon.
- **Memory:** 2560 MiB for each gateway replica, plus PostgreSQL, two Redis instances, the learner, monitoring and the
  host. Do not size from the gateway limit alone.
- **Disk:** PostgreSQL grows about 13 GiB a day at 50 requests a second, with 730-day billing retention by default. Give
  each gateway its own persistent journal volume.
- **Network:**
  - Allow `publish.djl.ai` on first boot, or pre-seed each replica's model-cache volume. On the tested installation each
    replica made one connection to it, and no other container connected outside its network.
  - Allow your providers. A provider on a private address must also be named in `POINTSMAN_EGRESS_ALLOWED_PRIVATE`.
  - Keep PostgreSQL, both Redis instances, the learner and the monitoring stores private. The shipped Redis instances
    do not require a password. The counter's ACL restricts commands but does not authenticate a caller with a secret; network isolation is essential.
- **TLS:** the proxy binds loopback port 8080. Put your own TLS edge and admin authentication in front of it.
- **Dashboard access:** the shipped `3001:80` mapping binds host interfaces, and the two-replica renderer leaves it in place. Before starting on a reachable server, restrict access using your reviewed host/network policy; do not assume the proxy's loopback setting also protects the dashboard. Use an approved tunnel or authenticated HTTPS access when your browser is on another machine.

Set the project name to the one you will keep for this installation. Commands assume Bash on the Linux deployment host and the extracted bundle as the working directory:

```bash
export POINTSMAN_PROJECT=pointsman
umask 077
```

For an existing installation, use its original project name. Do not choose a new name to apply a configuration update; that can create a different set of volumes.

## 1. Get and verify the artifacts

1. Check the release files against `SHA256SUMS`: `sha256sum -c SHA256SUMS`.
2. This bundle holds every file the commands below use. `RELEASE-IDENTITY.json` names the release commit
   `a6b8953974ff08372d8605bf968c07cb7b1c92cb`, the qualified commit `e5566afad1fec434a9e1159f86a3c719d5fb6d54` the images
   were built from, and every image, companion and file digest. You do not need the development repository: the source
   each image is built from is in its companion (step 6).
3. Get the images by digest. Each value in `ARTIFACT-PINS.json` is an image's OCI index digest.
   `PUBLICATION-DIGESTS.json` also lists each image's linux/amd64 platform-manifest digest and its configuration digest.
   Pin and pull the **index** digest. The verifier below pulls all release references from its manifest; you do not need to substitute names manually. Do not confuse an index digest with a platform-manifest or configuration digest.
4. Run the verifier from the bundle directory. Choose a new result filename if it already exists:

   ```bash
   python3 publication_verify.py verify PUBLICATION-DIGESTS.json ghcr.io/srinivas-reddy-gouru/pointsman v1.0.0 verify-result.json --pull --jar
   ```

   It requires every raw index and platform manifest to hash to its recorded digest, the `v1.0.0` tag to name the index,
   and the gateway image's `/app/app.jar` to hash to the release JAR. For the pulled image it applies your image store's
   rule: on the containerd store the image ID must equal the index digest; on the classic store the image ID is the
   configuration digest and the index must appear among the image's repo digests. The result records the store. If it
   reports any failure, stop.
5. If you load images from an archive instead, confirm with `docker image inspect` that every image ID equals its value
   in `ARTIFACT-PINS.json` (containerd store). If any differs, stop.
6. Each image's source and licence companion is published beside it as `ghcr.io/srinivas-reddy-gouru/pointsman-<name>:v1.0.0-source`; its
   manifest digest is in `COMPANION-DIGESTS.json`. You need it only for licence review or source.

## 2. Prepare configuration

Work in a private directory with `umask 077`; resolved Compose output contains secrets.

1. Work in the unpacked bundle. Choose a **project name**, for example `pointsman`, and check that no volume of that name
   exists yet: `docker volume ls -q --filter name=${POINTSMAN_PROJECT}_` must print nothing. The resolved file fixes its network and
   volume names to this project name, so a reinstall over old `${POINTSMAN_PROJECT}_*` volumes would silently reuse their data.
2. Create `docker/.env` from `docker/.env.example` only for a new installation (`cp docker/.env.example docker/.env`). Never overwrite an existing secret file. Set values on the uncommented `NAME=` lines; a later line overrides an
   earlier one, and the template also holds commented examples. Set at least:

| Setting | What to set | Note |
|---|---|---|
| `POINTSMAN_AUTH_PEPPER` | A strong, stable value | Back it up apart from the host. Changing it invalidates every virtual key. |
| `POINTSMAN_KEY_ENVIRONMENT` | `live` or `test`, explicitly | The gateway refuses to start without it. |
| `POINTSMAN_ADMIN_USERNAME`, `POINTSMAN_ADMIN_PASSWORD` | The first administrator | Seeds an empty admin table only. |
| `POSTGRES_PASSWORD`, `GF_SECURITY_ADMIN_PASSWORD` | Real values | Never the samples. |
| `OPENAI_API_KEY` and `ANTHROPIC_API_KEY` | Real keys for the providers you use | **Both must be non-empty or the gateway refuses to start.** For a provider you do not use, a placeholder is accepted; the gateway announces it at start. |
| Other provider keys | As needed | Environment only, never committed. |

3. Resolve the three profile files together, with your project name:

```bash
docker compose -p "$POINTSMAN_PROJECT" --env-file docker/.env -f docker/docker-compose.yml -f docker/docker-compose.v1.yml -f docker/docker-compose.qualified.yml config --format json > resolved-private.json
```

4. Pin every service to the release images. The tool refuses unknown services and changed qualified settings, removes
   build instructions and sets `pull_policy: never`. It never overwrites an existing output file.

```bash
python3 pin_deployment.py resolved-private.json ARTIFACT-PINS.json pinned-private.json
```

   By default each image becomes its local image ID, `sha256:<index>`, which the images pulled in step 1 have on the
   containerd store. *Classic store:* add `--reference-prefix ghcr.io/srinivas-reddy-gouru/pointsman` to write
   `ghcr.io/srinivas-reddy-gouru/pointsman-<name>@<index>` instead, the reference you pulled.

5. Render the two-replica deployment with the release proxy image:

```bash
python3 scripts/render_multi_instance.py --input pinned-private.json --output multi-instance-private --proxy-image sha256:ae699b2a27e223044552a74f763f7327b0a530ae2e256123b5f5b199b0ac27ad
```

   *Classic store:* `--proxy-image ghcr.io/srinivas-reddy-gouru/pointsman-proxy@sha256:ae699b2a27e223044552a74f763f7327b0a530ae2e256123b5f5b199b0ac27ad`.
   `--port` changes the proxy's loopback port from 8080.

6. Inspect `compose.json`, `haproxy.cfg` and `prometheus.json` in the output. The proxy must show round-robin, readiness
   checks and retries 0. Each replica must have its own journal volume and its own model-cache volume.

**Do not copy** the qualification-only settings listed in [SUPPORTED-TOPOLOGY-AND-SETTINGS](../supported-topology.md).

## 3. Start and check

1. Start the rendered deployment, with the same project name:

```bash
docker compose -p "$POINTSMAN_PROJECT" -f multi-instance-private/compose.json up -d --no-build --pull never
```

   `--pull never` is required: the proxy service the renderer adds has no `pull_policy` of its own.
2. On first boot each replica downloads the DJL native libraries, 438 MiB, from `publish.djl.ai` into its own empty
   model-cache volume; alternatively pre-seed each volume from a copy you have verified by hash. Never mount one writable
   model cache into both replicas. In the tested installation both replicas were ready 33 s after `up` began; later boots
   take about 18 s.
3. Check readiness on each replica and through the proxy, and that Prometheus scrapes both replicas as separate instances
   (`gateway_replica` `a` and `b`). Grafana's plugin list should show 15 bundled plugins with signature `valid`.
4. Add a provider and a model, a tenant with a budget and a key through the admin API, then send a small set of requests
   you can inspect, including one stream and one cancel. Confirm one usage row per request, no `UNKNOWN` provider
   dispatch, and that every reservation is settled with its charge.
5. Expect a few retryable `503 budget_recovering` responses on a tenant's first concurrent requests.
6. Measure steady state after a 2-minute warmup.

## Applying later configuration changes

Use the [v1 configuration update workflow](configure-pointsman.md#apply-a-v1-configuration-change) to re-resolve all three profiles, re-pin images and render both replicas under the same project name. Starting `docker/docker-compose.yml` alone is an evaluation deployment, not this release topology. The rendered service `gateway` is the proxy; the Java processes are `gateway-a` and `gateway-b`.

## 4. Before routing real traffic

- **Backup:** take and test a stopped-write PostgreSQL backup, restored with the same pepper. The sequence under Rollback
  is the tested one. Take a custom-format dump with `pg_dump -Fc` while all gateway writers are stopped, and restore-test it before relying on it. Do not overwrite that backup while recovering.
- **Recovery:** practise the counter Redis recovery and budget attestation in `docs/operating-notes.md`, section
  "Recovering budget trust after counter-store loss".
- **Alerts:**
  - `503 budget_unverifiable`;
  - counter latency;
  - cache errors and dropped stores;
  - usage-delivery backlog;
  - UNKNOWN dispatches;
  - memory;
  - free disk.
- **Rollback criteria:** decide them in advance.

## Rollback

**There is no in-place downgrade.** Running an older gateway on a newer schema, or rolling back a migration, is not
supported or tested.

**If v1 fails to start:**
1. The gateway validates and applies migrations before it serves anything. A failed migration leaves it unready, and
   PostgreSQL rolls the failed statement back.
2. Stop the gateways.
3. Keep the logs and the journal volumes.
4. Investigate before retrying.

**If you need to return to the previous state after v1 has served traffic.** Set `POINTSMAN_COMPOSE` to the active rendered file (for example, `multi-instance-private/compose.json`) and `POSTGRES_USER` to the configured database user. Keep the original `POINTSMAN_PROJECT`. The replicas are `gateway-a` and `gateway-b`; the service named
`gateway` is the proxy.

1. Stop every gateway replica, so nothing is writing: `docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" stop gateway-a gateway-b`.
2. Preserve each replica's journal volume, the counter Redis persistence and the current database. Do not delete them;
   they are evidence of spend.
3. Restore the verified stopped-write backup taken before the change, into an empty database in one transaction. The commands below **replace the current database**. First retain its current state and journals; verify that `pointsman-backup.dump` is the reviewed pre-change backup, not a newly overwritten file:

```bash
docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" exec -T postgres psql -U "$POSTGRES_USER" -d postgres -c 'drop database pointsman'
docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" exec -T postgres psql -U "$POSTGRES_USER" -d postgres -c 'create database pointsman'
docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" exec -T postgres pg_restore -U "$POSTGRES_USER" -d pointsman --no-owner --exit-on-error --single-transaction < pointsman-backup.dump
```

4. Declare the restore with a **new** id: add `POINTSMAN_BUDGET_RECOVERY_RESTORE_ID=<new id>` to `docker/.env`, move the
   previous `resolved-private.json`, `pinned-private.json` and output directory aside, then repeat section 2's resolve, pin
   and render. Start the replicas: `docker compose -p "$POINTSMAN_PROJECT" -f "$POINTSMAN_COMPOSE" up -d --no-build --pull never gateway-a gateway-b`.
5. Wait until the admin API answers through the proxy: repeat `GET /admin/budget/recovery` until it returns 200. The
   proxy sends the admin API and client traffic to separate backends and re-admits each replica in each backend after two
   passing checks, so for a few seconds after the replicas restart it can answer `503 No server is available` for the
   admin API while `/actuator/health/readiness` already answers 200. The 200 response shows the declared boundary.
6. Budgeted requests are refused, `503 budget_recovering`, before any provider call until you attest. Read
   `GET /admin/budget/trust` and each fenced tag's `GET /admin/budget/trust/{tag}/evidence`, then
   `POST /admin/budget/trust/{tag}/attest` with `expected_generation`, `evidence_ref` and balances no lower than each
   counter's `attestationFloor`, accounting for spend after the backup.
7. Drain each preserved journal with its original owner or a fenced recovery process. Never let two live writers share
   one journal. `python3 load-test/journal-records.py <journal> count` inventories a journal; its `drain` mode is for a
   stopped gateway only.
8. Reconcile spend recorded after the backup against the preserved journals and provider bills.

In the tested installation the restored database equalled the backup table by table, the refused request created no
provider call and was recorded as a 503 usage row with a refused, uncharged reservation, and the first request after
attestation was served and settled.

**Roll back the proxy alone:** re-render with the previous proxy image digest. The renderer refuses an unpinned image.

**Not supported:**
- upgrading from v0.x;
- zero-downtime upgrade;
- moving a running stream to another replica;
- replaying an ambiguous send.

## Security and HTTPS update

See [secure access and HTTPS](security-and-https.md) for the local security update,
account/session changes, private metrics credentials and the reviewed TLS boundary.
The loopback installer is not an Internet-facing HTTPS deployment. Existing pinned
release artifacts remain unchanged until a separately reviewed publication.
