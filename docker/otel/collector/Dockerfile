FROM python@sha256:0f086103b026048cc50cb5da25ec435c023c5241a83fc44daea593377abc61c4 AS build
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl bash git gzip tar make && rm -rf /var/lib/apt/lists/*
WORKDIR /recipe
COPY . /recipe/
RUN python3 /recipe/build.py /build && mkdir /out && cp /build/bin/otelcol-contrib /build/BUILD.json /out/ && rm -rf /build
FROM otel/opentelemetry-collector-contrib@sha256:bda8c1d727effc2f937d2a3470ea3f9ee189b8dd96d2385a2475b0b6f16ec3f8
COPY --from=build --chmod=755 /out/otelcol-contrib /otelcol-contrib
