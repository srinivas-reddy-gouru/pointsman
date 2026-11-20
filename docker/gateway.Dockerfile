# syntax=docker/dockerfile:1
# The gateway image (deployability arc, first slice). Reproducibility posture, stated:
# pinned base tags, dependencies resolved from the committed pom before source is copied
# (so a source edit rebuilds one layer, not the dependency tree), no snapshot dependencies,
# tests run in the estate - not here (-DskipTests: the image build is not a gate).
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace

# Dependency layer: changes only when the pom does.
COPY gateway/pom.xml pom.xml
COPY gateway/.mvn .mvn/
COPY gateway/mvnw mvnw
RUN chmod +x mvnw && ./mvnw --no-transfer-progress -q dependency:go-offline

COPY gateway/src src/
# go-offline caches the tree but famously misses a few plugin-side artifacts, so the package
# step stays online for the stragglers - the dependency layer above still does the bulk caching.
RUN ./mvnw --no-transfer-progress -DskipTests package

# glibc runtime, NOT alpine: the semantic cache's ONNX tokenizer natives need libstdc++,
# which musl cannot provide - found by running the image, not by reading the code.
FROM eclipse-temurin:21-jre
WORKDIR /app

# wget for the compose healthcheck; a real home because the embedder caches its model and
# tokenizer under ~/.djl.ai at FIRST BOOT (a runtime network fetch - mount a volume there to
# pin it and to survive restarts without re-downloading).
RUN apt-get update && apt-get install -y --no-install-recommends wget \
    && rm -rf /var/lib/apt/lists/* \
    && useradd -r -m -d /home/pointsman pointsman \
    && mkdir -p /home/pointsman/.djl.ai /data/usage && chown -R pointsman /home/pointsman /data/usage

# THE MINILM MODEL IS BAKED IN (v1 release profile, 24 September 2026). Without it the first boot
# downloads ~90 MB from GitHub, an air-gapped install cannot start the semantic cache, and the
# artifact actually served is whatever that branch holds that day. The download here is pinned to
# one Spring AI commit and verified against the SHA-256 the 23 September twelve-hour observation
# recorded for the model it ran (runtime-embedding-sha256.json), so the build fails rather than
# silently shipping different weights. The tokenizer is already on the classpath (the 512-window
# copy, CacheBackendConfig.BAKED_MINILM_TOKENIZER). Operators may still point
# POINTSMAN_CACHE_MINILM_MODEL_URI elsewhere; the ENV below is only the image default.
ARG MINILM_MODEL_URL=https://media.githubusercontent.com/media/spring-projects/spring-ai/78c4253cbbb9e6b7e70413333e693cc463e41ac7/models/spring-ai-transformers/src/main/resources/onnx/all-MiniLM-L6-v2/model.onnx
ARG MINILM_MODEL_SHA256=e3dde332c13808c718680e7bf74a574e7e5d06f55bd6e1527e51509dcb8206f3
RUN mkdir -p /opt/pointsman/models/all-MiniLM-L6-v2 \
    && wget -q -O /opt/pointsman/models/all-MiniLM-L6-v2/model.onnx "$MINILM_MODEL_URL" \
    && echo "$MINILM_MODEL_SHA256  /opt/pointsman/models/all-MiniLM-L6-v2/model.onnx" | sha256sum -c - \
    && chmod -R a+rX /opt/pointsman
ENV POINTSMAN_CACHE_MINILM_MODEL_URI=file:/opt/pointsman/models/all-MiniLM-L6-v2/model.onnx

# DJL (the tokenizer and engine natives) "calls home" when an engine loads: it reads the cloud instance-metadata service
# (169.254.169.254) and, on EC2, sends the instance id and region to a DJL telemetry bucket. Observed on the v1 profile
# (campaign 66, 11 October 2026: 8 gateway connection attempts to 169.254.169.254:80 at startup). Off in this image; an
# operator who wants it can set OPT_OUT_TRACKING=false. The natives themselves are still fetched from publish.djl.ai at
# first boot (see docs/how-to/deploy.md, startup network dependencies).
ENV OPT_OUT_TRACKING=true
# Release runtime is pinned independently of the moving base tag. This release is
# qualified on Linux x86_64 only; reject other architectures rather than copy an
# incompatible or unqualified JVM. Verify vendor checksum before replacing Java.
ARG TARGETARCH
RUN case "${TARGETARCH:-$(uname -m)}" in amd64|x86_64) ;; *) echo "Release runtime requires Linux x86_64" >&2; exit 2;; esac \
    && test "$JAVA_HOME" = /opt/java/openjdk \
    && wget -q -O /tmp/pointsman-jre.tar.gz 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jre_x64_linux_hotspot_21.0.13.1_2.tar.gz' \
    && echo '18f44fab9065217f3ba61d0eef8a7b5f3c3713aa7293001b0d4ac10ede3850f0  /tmp/pointsman-jre.tar.gz' | sha256sum -c - \
    && mkdir /tmp/pointsman-jre \
    && tar -xzf /tmp/pointsman-jre.tar.gz --strip-components=1 -C /tmp/pointsman-jre \
    && rm -rf /opt/java/openjdk \
    && mv /tmp/pointsman-jre /opt/java/openjdk \
    && rm /tmp/pointsman-jre.tar.gz
ENV JAVA_VERSION=jdk-21.0.13.1+2
# Refresh vendor security packages before final hardening; record resolved versions in the release SBOM.
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/*
# Application containers never need setuid/setgid helpers. Remove privilege bits
# from regular runtime files, retaining package records and runtime libraries.
# This reduces local privilege escalation paths; it does not patch OS CVEs.
RUN find /usr /bin /sbin -xdev -type f -perm /6000 -exec chmod a-s {} +
USER pointsman

COPY --from=build /workspace/target/*.jar app.jar

EXPOSE 8080

# WHAT THIS IMAGE DOES NOT CARRY, deliberately: the pepper (POINTSMAN_AUTH_PEPPER - the gateway
# refuses to start without it, and that refusal must survive containerisation), the key
# environment (POINTSMAN_KEY_ENVIRONMENT - declared, never defaulted, or production would mint
# test-marked keys), provider API keys, database and Redis coordinates, and the bootstrap
# admin credentials. All arrive from the environment; see docker/.env.example.
# WHY MaxDirectMemorySize IS PINNED, since the next person to read this line will want to delete it.
#
# When this flag is absent the JVM does not pick a fixed default: it sets the direct-buffer ceiling
# EQUAL TO THE MAX HEAP. The max heap here is itself implicit (MaxRAMPercentage=25 of whatever the
# container limit is), so the direct-buffer ceiling silently tracks the container size. Raise the
# limit from 2 GB to 4 GB and the heap goes 512m -> 1g and this ceiling follows it to 1g, without
# anything being written down. Pinning it decouples the two, so a limit change moves one number
# instead of two.
#
# 512m is a GUARD, not a saving, and the distinction was measured rather than assumed. On Linux
# (Ubuntu 24.04, cgroup v2, ZGC, MiniLM embedder, 15,000 cache-miss requests at 50 RPS) actual
# direct-buffer use plateaued at 199-213 MB and did NOT track the heap: 68 MB at a 256m heap,
# 169 MB at 512m, 203 MB at 1024m. Capping at 1024m-with-256m-cap moved total committed memory by
# 15 MB, which is noise. So this flag frees nothing on Linux; what it does is stop an unbounded
# ceiling from following the heap, and bound the blast radius of a direct-buffer leak.
#
# 512m rather than 256m deliberately. Measured peak use was 213 MB at only 50 RPS, which is 83
# percent of a 256m cap - too close to a hard OutOfMemoryError("Direct buffer memory") for a
# ceiling that has to hold at concurrencies nobody has measured. 512m leaves about 2.4x headroom
# over the observed peak and equals what the JVM already chooses at a 2 GB limit, so adopting it
# changes nothing about today's behaviour and only prevents tomorrow's drift.
#
# (An earlier macOS measurement showed this flag saving 529 MB. It does not reproduce on Linux -
# macOS was committing direct buffers in proportion to the ceiling. Do not restore that claim.)
#
# -XX:TrimNativeHeapInterval=60000 (v1 qualification gate 3, Q03.09, 25 September 2026): glibc keeps memory the
# process has freed resident across its per-thread arenas (up to 8 per CPU; 126-128 on the 16-CPU host). Measured on
# this image at 50 RPS: glibc's own malloc_info showed in-use flat at 310-400 MiB while free-but-resident chunks sat at
# 290-400 MiB; one System.trim_native_heap released 207 MiB of anon and changed nothing in use. With a trim every 60 s
# (A/B, 2 h each, everything else identical) anon ran 90-190 MiB lower, the final manual trim found 1.6 MiB left to
# return, and p99 latency and CPU were unchanged (681/682 ms sync, 2.88/2.87 cores). It does NOT remove the slow
# creep of 12-16 MiB/h seen in both arms; that is judged by the sustained runs. Evidence: v1 qualification gate 3.
# CVE-2026-114938 (Java4Shell): retain the mitigation on the patched Java21 runtime.
# Verify the effective flag after deployment; do not re-enable it without validation.
ENTRYPOINT ["java", \
            "-XX:-UseBASE64Intrinsics", \
            "-XX:+UseZGC", "-XX:+ZGenerational", \
            "-XX:MaxDirectMemorySize=512m", \
            "-XX:TrimNativeHeapInterval=60000", \
            "-jar", "app.jar"]
