# Linux amd64 build is the qualified release target.
FROM python@sha256:0f086103b026048cc50cb5da25ec435c023c5241a83fc44daea593377abc61c4 AS build
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl bash git gzip tar xz-utils make && rm -rf /var/lib/apt/lists/*
WORKDIR /recipe
COPY . /recipe/
RUN python3 /recipe/build.py /build \
 && mkdir /out && cp /build/bin/prometheus /build/bin/promtool /build/source/LICENSE /build/source/NOTICE /build/BUILD.json /out/ \
 && rm -rf /build
FROM prom/prometheus@sha256:89c1a644817e9ad70fa2af76c84898e327c1de7063735f962e8313b1e28672c3
COPY --from=build --chmod=755 /out/prometheus /bin/prometheus
COPY --from=build --chmod=755 /out/promtool /bin/promtool
COPY --from=build /out/LICENSE /LICENSE
COPY --from=build /out/NOTICE /NOTICE
