# Pin the reviewed HAProxy runtime; keep package metadata for security scans.
FROM haproxy@sha256:fc3afe2dc57167d227b2055c3145c65d89fe59529e59e71bc86559753f5015e5
USER root
RUN apk upgrade --no-cache libcrypto3 libssl3 \
    && find /usr /bin /sbin -xdev -type f \( -perm -4000 -o -perm -2000 \) -exec chmod a-s {} +
USER 65532:65532
