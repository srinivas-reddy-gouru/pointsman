# Pointsman v1 guided installer

This guide covers installer `1.0.1-installer.1` and the pinned v1 deployment bundle. The installer starts two gateway replicas, their proxy and backing services; it preserves durable accounting and streaming settings. It does not rebuild the gateway or include an AI model or provider credits.

**Check access before downloading.** Follow the release channel linked from [pointsman.dev](https://pointsman.dev/) and its [release status](https://pointsman.dev/docs/release-status/). If that channel is still private, obtain registry access from its owner. A successful authenticated installation does not establish anonymous download availability. Use the version-specific validation report for test results; this guide does not announce publication.

Pointsman controls access to AI models and records their usage. It does not include an AI model or provider credits. You need Docker Engine, Compose 2.24+ and buildx, Python 3.9+, and a Linux amd64 host. This candidate uses conservative admission guards of **16 GiB available RAM and 30 GiB free space** on both the Docker and installation filesystems. These guards are not measured minimum specifications or sufficient retention capacity for ongoing traffic. Allow extra disk space for cold image downloads: the 30 GiB guard is checked again before startup, after downloads. The CPU must support x86-64-v2. Remote Docker engines, ARM, Windows and native macOS installs are refused.

## One command after obtaining and verifying this package

Obtain the package and its trusted checksum through the reviewed release channel. Verify the archive, extract it into a private directory on the Linux host, enter that directory and run `sha256sum -c SHA256SUMS`. All entries must report `OK`. The older deployment bundle alone does not include this executable. From the verified installer package:

```bash
./pointsman install
```

The wizard asks for a key environment (`test` or `live`), administrator login and an optional provider credential. It generates the internal secrets once, verifies the release, starts two gateway replicas and the backing services, and waits for actual readiness. API and dashboard ports bind only to loopback. It makes **no provider test or generation request**.

Keep `pointsman-data/` private and persistent. It contains credentials, installation identity and the rendered configuration. Do not share it, move it while using this candidate, regenerate its pepper or delete Docker volumes. Back up credentials separately from the database, following the bundled recovery guide.

To inspect prerequisites without installing:

```bash
./pointsman doctor
```

The installer has no automatic Docker installation, host firewall changes, destructive reset, upgrade or downgrade. It will explain a refusal and retain its state. A failed registry check never falls back to `latest` or a source build.

## Once the gateway is ready

1. On this host, open `http://localhost:3001`. From your laptop, run `ssh -N -L 3001:127.0.0.1:3001 -L 8080:127.0.0.1:8080 YOUR_USER@YOUR_SERVER`, keeping that terminal open, then open `http://localhost:3001` on the laptop. Replace the two uppercase placeholders with your server login and hostname. This forwards the dashboard and API without exposing the database or Redis ports.
2. Display your administrator login privately with `./pointsman credentials`. It refuses output redirection. This login is different from a provider credential or an application's virtual key.
3. Open **Connect → Get started → First application request**. Add the provider credential reference, one enabled model with verified tokenizer/pricing metadata, an organization and a restricted virtual key. Use the provider credential supplied at installation; there is no automatic model/pricing inference.
4. Deliberately send a small request and inspect its corresponding request/accounting record. Provider tests and generation can cost money. A ready installation is not proof that a model is configured or that a paid request has succeeded.

If you selected `skip`, the gateway can start with placeholder bootstrap credentials but model setup is pending. Do not route a real model to those placeholders. This candidate does not yet offer a managed credential-update/configuration command; adding or rotating environment credentials after installation requires a separately reviewed configuration update, not edits to the managed files followed by a blind restart. Decide the first provider before installation when you want a complete first-request walkthrough.

## Ordinary operations

Run from the same package directory, or specify `--directory` with the absolute installation directory:

```bash
./pointsman status
./pointsman logs
./pointsman stop
./pointsman start
./pointsman resume
```

- `status` reports readiness separately from first-request verification and exits nonzero when unready.
- `logs` prints bounded logs with known installation secrets redacted. Review before sharing; redaction cannot guarantee absence of every sensitive value.
- `stop` preserves containers, journals, database and counter volumes. It interrupts active traffic: use a maintenance window.
- `start` reuses the same secrets, project, image digests and volumes. Budget trust can require the existing recovery procedure after a counter-store restart; the installer never attests automatically.
- `resume` verifies identity and retained files before continuing an interrupted preparation/startup. It does not delete failed files. An interruption before secret identity was recorded requires manual review rather than regeneration.
- Repeating `install` on the same directory reports the existing installation, without regenerating secrets or starting a second stack.

Timeouts preserve services/data for diagnosis. If a managed file has changed, do not erase the state file to bypass verification. The installer deliberately refuses an unreviewed change.

## Restart and recovery checkpoints

For planned maintenance, pause new application requests and drain active streams before `stop`. After `start`, run `status`, then check budget trust before reopening traffic. Repeating `install` on a stopped installation does not start it. Use the same package and persistent directory; this is not an upgrade workflow.

A counter-store restart can cause `503 budget_recovering` or `budget_unverifiable` even when all services are ready. Do not reset the store or repeatedly retry generation requests. Use a root-admin identity to read `GET /admin/budget/trust` and each affected tag's `GET /admin/budget/trust/{tag}/evidence` (URL-encode the tag). Preserve the database, Redis persistence, both replica journals and provider records.

Follow the [budget-trust recovery runbook](https://pointsman.dev/docs/operating-notes/#recovering-budget-trust-after-counter-store-loss). An operator must review uncertain reservations and any backup gap before attesting the current generation. Balances mean integer micro-dollars **already charged/reserved**, not remaining allowance; never substitute zeros or assume the gateway's lower bound proves completeness. A generation conflict requires a new review, and an uncertain response requires re-reading state before resubmission. Confirm `TRUSTED` with `ACTIVE` activation and store checks on both replicas before resuming traffic. Leave unverifiable tags fenced.

A database restore also requires a declared restore boundary. It is not an ordinary restart; arrange a reviewed configuration update instead of editing installer-managed files or deleting their verification state. Never use `down -v`, volume pruning, `FLUSHALL`, a new pepper or weaker accounting settings as recovery shortcuts. The installation directory alone is not a database backup.

## Unattended installation

Create a private JSON file (`chmod 600 setup.json`). It must belong to the executing user. Do not put secrets in command arguments or version control. For example, the following describes the **shape**, not credentials to copy into production:

```json
{
  "environment": "test",
  "admin_username": "admin",
  "provider_credentials": {}
}
```

An omitted `admin_password` is generated. To configure a provider before installation, populate `provider_credentials` with a real environment-name/credential pair such as `OPENAI_API_KEY`; custom names must end in `_API_KEY`. Bootstrap providers without supplied credentials receive `dummy-key` and must not be used for real traffic. `allowed_private_provider_hosts` accepts explicit private provider hostnames for an operator-controlled compatible service; it does not enable arbitrary private egress.

`test` and `live` distinguish the application keys Pointsman issues. Selecting `test` does **not** make a provider free or simulate its responses. Installer validation uses a separate simulated provider and placeholder credentials; ordinary installations must supply their own provider account.

```bash
./pointsman install --config setup.json --yes
```

For two independent test installations, use different new directories, project names and ports. The installer refuses an existing project's resources and never removes unrelated containers or volumes. Published ports other than dashboard/API, if a profile is enabled in a future reviewed package, must remain loopback-bound.

## What changes versus the release bundle

The original bundle remains checksum-identical. Its own pinning and replica-rendering tools are reused. Generated configuration changes are restricted to installer ownership labels, an explicit `pull_policy: never`, and loopback host bindings (with chosen dashboard/API host ports). HAProxy request configuration, gateway images/JAR, journal volumes, service environment, semantic cache and eight qualified settings are preserved. Each replica receives its own journals and native-model cache. The renderer's private-file permissions are retained.

The original bundle and every image are verified before use. Registry access and installation correctness are separate checks: while packages are private, use an existing authorized login; after publication, follow the release channel's anonymous-download verification result. Installer validation uses isolated simulated providers and covers durable accounting, streaming and reviewed restart recovery. It does not establish real-provider reliability, maximum throughput or host-level high availability.

## Build a package locally (maintainers only)

```bash
python3 scripts/installer/build_package.py --bundle /path/to/verified/pointsman-v1.0.0-deploy --output /path/to/new-installer-package
```

The builder refuses an existing output and a changed bundle, and writes checksums for the installer and nested bundle. It performs no push, image build or deployment. Distribute the resulting trusted checksum through the reviewed release channel when publication is authorized; an untrusted checksum beside an untrusted download does not establish authenticity.

## Maintainer checks

Installer controls use the verified deployment bundle as an explicit fixture, and a local `docker-compose` binary for configuration rendering. They simulate engine/HTTP startup; they do not start containers or make provider calls. From the repository root, with Python 3.9+ and Compose 2.24+ available:

```bash
POINTSMAN_TEST_BUNDLE=/absolute/path/to/verified/bundle \
  python3 -m unittest discover -s scripts/installer/tests -p 'test_*.py' -v
```

An unset fixture variable is a setup error. The separate fresh-install validation includes real isolated Docker engines, persistence and streaming checks; these offline controls do not replace it.

## Security and HTTPS update

See [secure access and HTTPS](../../docs/how-to/security-and-https.md) for the local security update,
account/session changes, private metrics credentials and the reviewed TLS boundary.
The loopback installer is not an Internet-facing HTTPS deployment. Existing pinned
release artifacts remain unchanged until a separately reviewed publication.

## Preloaded private or offline images

If all eleven exact pinned OCI images are already loaded, run `./pointsman install --local-images`. This explicitly selects local content verification instead of downloading: every OCI blob, index, platform manifest and the embedded JAR is checked before startup. Missing or changed images stop installation. The selected mode is retained for `resume`; it never falls back to an older image or a source build. This is not evidence of anonymous registry availability.

## Building the distribution

The source entry point contains an unresolved bundle pin and deliberately cannot install. Release packaging supplies the independently reviewed SHA-256 of `bundle/SHA256SUMS` to `build_package.py --bundle BUNDLE --bundle-sha256 HASH --output NEW_DIRECTORY`. The builder refuses a mismatch and writes the fixed pin into the packaged executable. End users run that checksummed package, not the unbound source template.
