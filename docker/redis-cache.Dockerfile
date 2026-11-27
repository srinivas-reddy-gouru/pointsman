FROM redis@sha256:41ed50f5c0d9cf8b2151ad63df24ba96d018ccc84804d0688e9b9f1ed3d9f558
RUN apk upgrade --no-cache \
 && v="$(apk info -v libcrypto3 | sed -n 's/^libcrypto3-//p')" \
 && [ -n "$v" ] && [ "$(apk version -t "$v" 3.5.9-r1)" != "<" ] \
 && rm -rf /var/cache/apk/*
