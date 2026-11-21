# Tempo source build

Build with `docker build -f docker/otel/tempo/Dockerfile docker/otel/tempo` on Linux amd64 with x86-64-v2 support. Tempo 3.1.1 source, Go 1.27.4, dependency locks and both output hashes are pinned. Updated dependencies include x/net, x/crypto, go-jose and OpenTelemetry; the distroless runtime also updates certificate and timezone data. No shell or package manager is added to the final runtime.

The recipe reproduced the tested Tempo and CLI binaries. Two independent comparisons matched every root filesystem member, permission, owner, link and runtime configuration field. Recipe image: `sha256:677126e67aacbee89a7148a121083e708b0c1b52fe0e342646119a3aae42d81a`.

Tempo 3 monolithic local storage needs no Kafka. The supplied configuration explicitly enables compaction and retains 48 hours. Two fresh same-version store/archive/restore sequences passed. Existing Tempo 2 data is not covered: follow the deployment migration instructions, preserve a verified backup, and validate a separate restored copy before upgrade. Do not downgrade a volume that Tempo 3 has opened.

Keep upstream AGPL source and notices with the downstream build materials. The pinned upstream archive plus the supplied dependency locks and build scripts describe the changes. Image redistribution and corresponding-source delivery remain part of the publication decision. See `docs/project/record/runtime-remediation-2026-11-20.md`.
