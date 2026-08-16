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
    && mkdir -p /home/pointsman/.djl.ai && chown -R pointsman /home/pointsman
USER pointsman

COPY --from=build /workspace/target/*.jar app.jar

EXPOSE 8080

# WHAT THIS IMAGE DOES NOT CARRY, deliberately: the pepper (POINTSMAN_AUTH_PEPPER - the gateway
# refuses to start without it, and that refusal must survive containerisation), the key
# environment (POINTSMAN_KEY_ENVIRONMENT - declared, never defaulted, or production would mint
# test-marked keys), provider API keys, database and Redis coordinates, and the bootstrap
# admin credentials. All arrive from the environment; see docker/.env.example.
ENTRYPOINT ["java", "-XX:+UseZGC", "-XX:+ZGenerational", "-jar", "app.jar"]
