# Grafana source and signed-plugin build

Build with `docker build -f docker/grafana-runtime/Dockerfile docker/grafana-runtime` on Linux amd64. The core is Grafana 13.3.1 rebuilt using pinned Go 1.27.4 and workspace dependency locks. The vendor frontend, startup script and nonroot user remain. Fourteen complete official signed plugin archives are pinned by SHA-256; no signature bypass or development mode is enabled.

The recipe requires core binary `7a95c3bf775a64bc1ddcfe92326d8f927124ab2bb30b138d7c7c91a073c68c44`. Its image `sha256:490728107dd135d98e5b00c53ff4a8a90fe0f6e0da4637836dcb26f8f2e134a1` matches all component-tested runtime files, ownership, modes, links and configuration. The only differing file is APK's build log: two independent checks proved the identical upgrade command/package operations with a different execution timestamp. The original strict byte-comparison failure is retained.

OS and core scans reported zero findings. Forty signed-plugin scanner occurrences remain in the exact-source/configuration assessment; this is not a claim of patched or universally safe plugin binaries. In particular Grafana internal/plugin OTLP tracing must remain disabled until signed fixes or a fresh assessment are available. This does not disable gateway tracing. See `docs/project/record/monitoring-security-assessment-2026-11-20.md`.

The build fails if the installed OpenSSL or zlib versions differ from the validated package versions. A repository update may therefore require an intentional recipe update and revalidation. Allow about 30 GB of compiler headroom plus operating reserve; do not build beside production traffic.

The pinned source archive, all 104 workspace lock files and these build scripts record the downstream core changes. Preserve upstream AGPL source/license notices and the unmodified signed plugin archives with any distribution. Publication remains a separate decision. Fresh Grafana SQLite stores and same-version archive/restore were tested; arbitrary existing-database upgrades are not covered.
