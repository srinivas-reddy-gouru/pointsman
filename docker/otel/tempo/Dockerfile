FROM python@sha256:0f086103b026048cc50cb5da25ec435c023c5241a83fc44daea593377abc61c4 AS build
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl bash git gzip tar make && rm -rf /var/lib/apt/lists/*
WORKDIR /recipe
COPY . /recipe/
RUN python3 /recipe/build.py /build && mkdir /out && cp /build/bin/tempo /build/BUILD.json /out/ && rm -rf /build
FROM debian@sha256:734a72b3d6142a71993b4bc580ca01d8ca687f77a2c422d96a961d3376b179bc AS packages
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install --no-install-recommends -y ca-certificates=20250419~deb12u2 tzdata=2026f-0+deb12u1 && rm -rf /var/lib/apt/lists/*
FROM grafana/tempo@sha256:24ded48437b982348fdb52d6353d6e0a6ea519e57b0517d6065d419112d4032c AS vendor
FROM gcr.io/distroless/static-debian12@sha256:d75cdd72874d4790092fcb1b058493ecf6bb5bf2b2b897045b00ff01d91843f2 AS previous
COPY --from=vendor /etc/passwd /etc/passwd
COPY --from=vendor /etc/group /etc/group
COPY --from=vendor --chown=10001:10001 --chmod=0700 /var/tempo /var/tempo
COPY --from=build --chmod=755 /out/tempo /tempo
FROM packages AS assemble
COPY --from=previous / /out/
RUN rm -rf /out/etc/ssl/certs /out/usr/share/zoneinfo /out/usr/share/ca-certificates &&     cp -a /etc/ssl/certs /out/etc/ssl/certs &&     cp -a /usr/share/zoneinfo /out/usr/share/zoneinfo &&     cp -a /usr/share/ca-certificates /out/usr/share/ca-certificates &&     cp -a /etc/localtime /etc/timezone /etc/ca-certificates.conf /out/etc/ &&     dpkg-query -s ca-certificates > /out/var/lib/dpkg/status.d/ca-certificates &&     dpkg-query -s tzdata > /out/var/lib/dpkg/status.d/tzdata &&     : > /out/var/lib/dpkg/status.d/ca-certificates.md5sums &&     : > /out/var/lib/dpkg/status.d/tzdata.md5sums
FROM scratch
COPY --from=assemble /out/ /
USER 10001:10001
ENTRYPOINT ["/tempo"]
