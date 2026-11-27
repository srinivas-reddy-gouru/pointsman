# Install Pointsman v1.0.0

[Website](https://pointsman.dev/) · [Release status](../release-status.md) · [Supported topology](../supported-topology.md)

Use the installer package and trusted checksum from the release channel linked from [pointsman.dev](https://pointsman.dev/). Check [release status](../release-status.md) for access and version-specific validation results. Private packages require owner-authorized registry access; authenticated installation checks do not prove anonymous availability. You do not need a source checkout to deploy Pointsman.

## Start here: what are you installing?

Pointsman sits between your application and an AI model provider. Your application sends a request to Pointsman; Pointsman checks who may use the model, applies the configured controls, forwards the request and records usage. It does not include a hosted AI model or free provider credits.

The first useful milestone is **one request that you can find in the dashboard**, not a tuned routing policy. Start with one provider, one enabled model and one restricted application key. Adaptive routing, semantic-cache tuning and additional teams can wait until that path works.

| In this guide | Meaning |
|---|---|
| Deployment host | The Linux machine that runs Pointsman. Run installation commands in its terminal, even if you read this page on a laptop. |
| Provider | The service that generates an answer, such as an OpenAI-compatible service. Real hosted providers normally charge for requests. |
| Provider credential | A secret issued by that provider. Pointsman uses it to call the provider; it is not your application's Pointsman key. |
| Administrator login | Your username and password for managing Pointsman in the dashboard. |
| Virtual key | A separate key issued by Pointsman for an application, with model permissions and limits. |
| Replica | One running copy of the gateway. The supported v1 installation runs two, behind one entry point. |

You will install several containers together. PostgreSQL retains configuration and accounting, Redis provides shared counters and caching, and the dashboard lets you administer the gateway. Each replica also retains a private usage journal so pending accounting can be recovered. You do not have to configure these services independently, but you must preserve their data when stopping the installation.

## 1. Check your Linux host

The installer starts the supported two-replica profile behind one proxy, with persistent stores on one host. Two replicas protect against some gateway-process failures; they do not protect against losing that host or its disk. The qualified 50 requests per second is a tested workload, not your hardware's maximum.

| Prerequisite | What to check |
|---|---|
| Machine | Linux amd64 with x86-64-v2 CPU support. Native macOS, ARM and Windows installs are refused. Your laptop can still be your SSH/browser client. |
| Tools | Docker Engine with a reachable local daemon, Compose **2.24+**, buildx and **Python 3.9+**. Install Docker using its [official Linux instructions](https://docs.docker.com/engine/install/). Remote Docker contexts are not supported. |
| Memory | At least **16 GiB available RAM** at the installer's capacity checks. Installed RAM is not the same as currently available RAM. |
| Disk | At least **30 GiB free** on both the Docker and installation filesystems at the checks, including the check after image downloads. Allow extra space for those downloads and ongoing database/journal growth; starting with exactly 30 GiB is not sufficient for a cold install. |
| Network | Access to the approved registry, initial native/model downloads and your chosen provider. While packages are private, existing registry authorization is required. See the [network dependencies](../how-to/deploy.md#0-before-you-start). |
| Provider | An authorized provider endpoint, its credential, and verified model/tokenizer/pricing metadata. Pointsman includes no model credits. |

These are conservative installer admission guards, not a measured minimum-hardware specification. The installer does not install Docker, change your host firewall or tune the host for you. Check [supported topology and settings](../supported-topology.md) before choosing a machine.

## 2. Obtain and verify the installer package

**The installer is not a public download yet.** For a private review, use the installer package and trusted checksum supplied through the approved release channel. Otherwise, wait for availability on the [release status page](../release-status.md). There is no published `curl | sh` installation endpoint, and you do not need access to the private development repository.

The **installer package** contains `pointsman`, `SHA256SUMS` and the unchanged deployment bundle under `bundle/`. The older deployment bundle alone does not contain the `pointsman` command. If you intentionally use that bundle, follow the separate [manual deployment guide](../how-to/deploy.md#manual-bundle-installation) instead of mixing the two procedures.

Verify the downloaded archive against the checksum from the trusted release channel, extract it into a private directory on the Linux host, and enter that directory. A checksum obtained only from the same untrusted download is not proof of authenticity. Then check the extracted files and host:

```bash
sha256sum -c SHA256SUMS
./pointsman doctor
```

**Checkpoint:** all package checksums report `OK`, and `doctor` succeeds. It checks prerequisites without starting the gateway. If either command fails, stop at that step and fix the reported cause. A registry 401/403 is an access failure; do not replace a pinned image with `latest`.

## 3. Install with one command

From the verified installer package directory on the Linux host:

```bash
./pointsman install
```

The wizard asks for your administrator login, a `test` or `live` key environment and an optional provider credential. It generates internal secrets once, verifies the exact release images, starts the backing services and both gateway replicas, and waits for the API, dashboard and administrator access. It does not make a provider test or generation call. Choosing `test` changes the key environment; it does **not** turn a real provider into a free simulator.

**Checkpoint:** the command prints `GATEWAY_READY`. This means the installation is ready for configuration, not that a model is already registered or that budget trust has been verified after a recovery.

Keep the package and its `pointsman-data/` directory. The latter contains private credentials, installation identity and rendered configuration; the database, counter store and each replica's journals also live in persistent Docker volumes. Back up credentials separately and preserve those volumes. The authentication pepper is generated once: changing it invalidates existing virtual keys. Do not copy only `pointsman-data/` and assume you have backed up the database.

If startup times out, keep the existing installation and use `status`, `logs`, then `resume` after fixing the cause. Do not repeatedly create new installations. The installer deliberately refuses changed managed files instead of silently adopting them.

### Open the dashboard from the right machine

The installer binds the dashboard at `http://localhost:3001` and the API at `http://localhost:8080` **to loopback only**. This is stricter than the manual bundle's dashboard mapping. Neither address exposes the installation to the Internet.

If your browser is on a laptop and Pointsman is on a server, run this in a laptop terminal, replacing `YOUR_USER` and `YOUR_SERVER`, and keep the terminal open:

```bash
ssh -N -L 3001:127.0.0.1:3001 -L 8080:127.0.0.1:8080 YOUR_USER@YOUR_SERVER
```

Now open `http://localhost:3001` on the laptop. On the deployment host, display the administrator login privately:

```bash
./pointsman credentials
```

This command requires an interactive terminal and refuses output redirection. Sign in with that administrator, not your provider credential or an application's virtual key. For shared access, arrange a reviewed HTTPS edge and access controls; do not expose PostgreSQL or Redis to solve a connection problem.

Continue with **Connect → Get started → First application request**, illustrated in the [dashboard tour](dashboard.md#choose-a-setup-recipe). If you skipped provider credentials, readiness is still possible, but real model setup is pending. Placeholder credentials must not be used for real traffic. This installer has no managed credential-update command yet; adding or rotating environment credentials afterwards requires a reviewed configuration update. Choose the first provider before installation for the simplest complete walkthrough.

## 4. Connect an application

After readiness passes, [register a provider and model](../how-to/add-a-provider-and-a-model.md), then [issue a virtual key with a budget](../how-to/issue-keys-and-set-budgets.md). In v1's exact-tokenizer profile every model needs a declared supported `capabilities.token_encoding`. Provider credentials must already be present on both replicas; the application uses only its Pointsman virtual key.

| First-request step | Result to look for |
|---|---|
| Connect a provider | Its credential reference resolves on both gateways. Testing a real connection can cost money; it does not happen merely by reading the guide. |
| Enable one model | The provider, exact model ID, tokenizer and prices match the model you intend to call. Do not guess metadata to dismiss an error. |
| Create an organization and restricted key | The key permits that model and belongs to the intended budget scope. Store the full key when it is shown; it is separate from the administrator login. |
| Send and inspect | You receive an answer and find the corresponding request record, served model and accounting state. An answer alone does not prove provider-invoice accuracy. |

On the deployment host, set the gateway URL, the newly issued key and a permitted model. Use your HTTPS endpoint instead of loopback when calling from another machine:

```bash
export POINTSMAN_URL=http://localhost:8080
export POINTSMAN_KEY='<your-issued-pointsman-key>'
export POINTSMAN_MODEL='<your-enabled-model-id>'
curl --fail-with-body -sS "$POINTSMAN_URL/v1/models" \
  -H "Authorization: Bearer $POINTSMAN_KEY" | jq .

jq -n --arg model "$POINTSMAN_MODEL" '{model:$model,
  messages:[{role:"user",content:"Say hello in one sentence."}],
  max_tokens:32,stream:false}' | curl --fail-with-body -sS \
  --dump-header response-headers.txt "$POINTSMAN_URL/v1/chat/completions" \
  -H "Authorization: Bearer $POINTSMAN_KEY" \
  -H 'Content-Type: application/json' -H 'X-Cache-Control: no-store' --data-binary @-
```

`no-store` makes this a provider-path check rather than a cache demonstration. Inspect the response, `X-Request-ID`, served-model evidence and the request record. Do not add an automatic retry loop: an ambiguous provider outcome can mean the provider performed work. Real-provider requests incur charges. Continue with the [streaming example](../reference/client-api.md#stream-a-completion) and [cancellation, charging and retry behavior](../cancellation-and-billing.md).

## 5. Stop, restart or recover the same installation

Run these commands from the **same installer package directory**. The default state directory is `./pointsman-data`; if you chose another directory, pass that same absolute path with `--directory` on every command. Changing directories accidentally can select a different installation.

| Situation | Command | What happens |
|---|---|---|
| Check the installation | `./pointsman status` | Checks services, readiness and administrator access; exits nonzero if unready. This is not a provider request or a budget-recovery check. |
| Investigate a problem | `./pointsman logs` | Shows bounded logs with known installation secrets redacted. Review before sharing; not every sensitive value can be detected. |
| Planned maintenance | `./pointsman stop` | Stops services and keeps containers, configuration, secrets, journals and database/counter volumes. Active requests can be interrupted. |
| Restart the stopped installation | `./pointsman start` | Uses the same project, image pins, secrets and volumes, then waits for readiness. |
| Continue an interrupted installation | `./pointsman resume` | Verifies saved identity and files before continuing preparation/startup. It is not a reset or repair of damaged data. |

For a planned restart, pause new application traffic and allow in-flight streams to finish before stopping. Run the commands separately so you can inspect each result:

```bash
./pointsman stop
./pointsman start
./pointsman status
```

**Before reopening traffic, check budget trust as described below.** Repeating `install` only reports an existing installation; it does not start a stopped stack. If `resume` refuses because initialization was interrupted before its identity was recorded, preserve the directory and investigate rather than deleting state or regenerating secrets.

### Services are ready, but requests say budget_recovering

A restart of the Redis counter store can change the identity used to trust its balances. The gateway may then refuse budgeted requests with `503 budget_recovering` or `budget_unverifiable`, even when the dashboard and readiness endpoint work. This fence prevents spending against an unproven balance. Restarting repeatedly will not establish that balance.

1. Keep affected application traffic paused. Preserve the database, Redis persistence and both replica journals; keep any backup boundary and provider usage records.
2. With a root-admin identity, read `GET /admin/budget/trust`. For each fenced/recovering tag, read `GET /admin/budget/trust/{tag}/evidence`, URL-encoding the tag. Review outstanding reservations, uncertain outcomes and any backup gap.
3. Follow [Recovering budget trust after counter-store loss](../operating-notes.md#recovering-budget-trust-after-counter-store-loss) to prepare and submit an operator-reviewed attestation. Its balances are **integer micro-dollars already charged or reserved**, not remaining allowance. A recorded lower bound is not proof that all spend has been recovered. Never fill balances with zero just to reopen traffic.
4. Confirm the affected tags are `TRUSTED` with `ACTIVE` activation and verify store checks on **both replicas**. If a generation changed or a response was uncertain, re-read and review the state before another submission. Leave unverifiable tags fenced.
5. Only then resume application traffic. A deliberately chosen small provider request can confirm the customer path, but it may incur charges; do not automatically retry an ambiguous generation.

The installer never attests automatically. A **database restore** is a separate incident: it requires the declared restore boundary and complete recovery procedure, not just `start`. Do not manually edit installer-managed configuration to add restore settings; arrange a reviewed update while retaining the installation identity.

Never use `docker compose down -v`, volume pruning, `FLUSHALL`, deletion of trust rows, a new pepper, or disabling durable accounting as a restart fix. See [Operating notes](../operating-notes.md) for backups and incident recovery, and [cancellation and retry behavior](../cancellation-and-billing.md) before replaying an interrupted request.

## If a step fails

| What you see | What it means | What to do next |
|---|---|---|
| Registry `401` / `403` or a missing release manifest | The approved artifact could not be downloaded | Check [release availability](../release-status.md). Keep the error; do not switch to `latest` or an unrelated image. |
| `exec format error` or an illegal instruction | The image or one of its components may not match the host | Check the architecture and CPU requirements before retrying. |
| Cannot connect to the Docker daemon | Docker is stopped, the selected context is wrong or your account cannot access it | Fix Docker using its installation instructions; no gateway setting can repair this. |
| Configuration or identity verification fails | A required value is missing or a managed file has changed | Preserve the directory and inspect the named mismatch. Do not edit the state/checksum record to bypass it. |
| Port already in use / output directory already exists | Another installation or an earlier attempt may own the resource | Identify it first. Keep its data; choose a reviewed fresh output only when you know what it belongs to. |
| Startup remains unready | A dependency, download, secret, mount or resource check may have failed | Run `./pointsman status` and `./pointsman logs` for the same installation and inspect the named service. Do not disable durable accounting to get a green status. |
| Dashboard loads but cannot sign in | Dashboard reachability and administrator authentication are different checks | Confirm the configured administrator and the gateway connection. Replacing environment values does not reset an existing admin account. |
| No permitted model / tokenizer error | The model registry or key permissions are not ready | Follow the provider/model and key steps above; do not substitute an unrestricted admin credential. |
| `budget_recovering` / `budget_unverifiable` | Budget trust is not yet established | Read the [operating procedure](../operating-notes.md). Never reset counters or repeatedly replay generation requests. |
| Provider timeout or `upstream_outcome_unknown` | The provider may have performed work even without an answer reaching you | Inspect the request record and [retry guidance](../cancellation-and-billing.md) before another generation. |

For further diagnosis, retain the release version, failed step, HTTP status/request ID and a redacted error. Never publish your `.env`, resolved Compose file, provider keys, virtual keys or an unreviewed diagnostic archive. The [request diagnosis guide](../how-to/diagnose-a-request.md) explains how to inspect both replicas.
