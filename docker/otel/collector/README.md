# OpenTelemetry Collector source build

Build with `docker build -f docker/otel/collector/Dockerfile docker/otel/collector` on Linux amd64. The complete contrib distribution at 0.165.0 is retained. Source archives, the Go 1.27.4 toolchain, dependency locks and the expected binary are pinned; a changed output fails the build. x/crypto is updated to 0.59.0. No compiler or downloaded module cache remains in the runtime image.

The recipe reproduced binary `d69bbc31f794566fcfe735287a7c7d997ffcf4f0bb766981d07ff72f547a4043`. Two independent comparisons matched every root filesystem member, permission, owner, link and runtime configuration field to the scanned and component-tested image. Recipe image: `sha256:8f68ec98586a7f4499cd6742434c42dcad605532ba3399c7d1a77c4b9fb73b20`.

Collector and Tempo passed two fresh-store ingestion/query/restore sequences, including lone-span timer and 512-span batch behavior. This is monitoring evidence, not gateway endurance qualification. The compiler's disk needs are much larger than the runtime image; allow approximately 30 GB of build headroom plus operating reserve. Do not build on a host serving qualification or production traffic.

Upstream source and notices remain available through the pinned source archive. Preserve upstream license/notice files when redistributing the image. See `docs/project/record/runtime-remediation-2026-11-20.md` for the evidence scope.
