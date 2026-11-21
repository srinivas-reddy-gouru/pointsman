# Prometheus runtime rebuild

Build with `docker build -f docker/prometheus/Dockerfile docker/prometheus`. Linux amd64 only. The source archive, Go and Node toolchains, pnpm package, dependency locks and final binary hashes are pinned. Both the Mantine and legacy React interfaces are included; no plugins or runtime features are removed. The runtime inherits the original Prometheus non-root user, command, port and data directory.

Go1.27.4, golang.org/x/net0.62.0 and golang.org/x/crypto0.59.0 remediate the paired vendor findings. Compilation must reproduce both independently tested binary hashes; a mismatch stops the build and requires investigation and fresh validation. Successful image creation alone is not a runtime qualification.

The builder removes only its own `/build` scratch before committing the layer. Runtime images never contain the compiler, package manager or build caches. Build dependencies are downloaded from pinned primary sources; npm integrity and Go sum verification remain enabled. Upstream UI warnings remain visible, following the pinned upstream recipe's CI setting.

Validated on Linux amd64: the recipe reproduced both sealed binary hashes; the resulting image passed two clean scans with both binaries detected, and 52 runtime checks across two fresh TSDB save/restore sequences. Config/rule source tests passed 361 tests and subtests twice on these identical binaries. This covers same-version data restore, not migration from arbitrary historical Prometheus databases. See `docs/project/record/runtime-remediation-2026-11-20.md`.
