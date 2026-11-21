FROM python@sha256:0f086103b026048cc50cb5da25ec435c023c5241a83fc44daea593377abc61c4 AS build
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl bash git gzip tar make && rm -rf /var/lib/apt/lists/*
WORKDIR /recipe
COPY . /recipe/
RUN python3 /recipe/build.py /build && mkdir /out && cp /build/bin/grafana /build/BUILD.json /out/ && rm -rf /build
RUN python3 /recipe/prepare_plugins.py /plugins && rm /plugins/*.zip
FROM grafana/grafana@sha256:1c88285f1dd391a62232c010e6c224846e6a73bdc583b3365be2eba614b7919e
USER root
RUN apk upgrade --no-cache libssl3 libcrypto3 zlib \
    && apk info -e libssl3=3.5.9-r1 >/dev/null \
    && apk info -e libcrypto3=3.5.9-r1 >/dev/null \
    && apk info -e zlib=1.4-r0 >/dev/null
COPY --from=build --chmod=755 /out/grafana /usr/share/grafana/bin/grafana
RUN rm -rf /usr/share/grafana/data/plugins-bundled/cloudwatch /usr/share/grafana/data/plugins-bundled/elasticsearch /usr/share/grafana/data/plugins-bundled/grafana-postgresql-datasource /usr/share/grafana/data/plugins-bundled/grafana-pyroscope-datasource /usr/share/grafana/data/plugins-bundled/influxdb /usr/share/grafana/data/plugins-bundled/jaeger /usr/share/grafana/data/plugins-bundled/loki /usr/share/grafana/data/plugins-bundled/mssql /usr/share/grafana/data/plugins-bundled/mysql /usr/share/grafana/data/plugins-bundled/opentsdb /usr/share/grafana/data/plugins-bundled/prometheus /usr/share/grafana/data/plugins-bundled/stackdriver /usr/share/grafana/data/plugins-bundled/tempo /usr/share/grafana/data/plugins-bundled/zipkin
COPY --from=build --chown=472:0 /plugins/plugins/ /usr/share/grafana/data/plugins-bundled/
USER 472
