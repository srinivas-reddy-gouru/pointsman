FROM redis@sha256:e4ee3e03ce8f75471f40937a7c6b2b0e500390b6812fcdf5cb32c01295ded446
RUN apk upgrade --no-cache \
 && v="$(apk info -v libcrypto3 | sed -n 's/^libcrypto3-//p')" \
 && [ -n "$v" ] && [ "$(apk version -t "$v" 3.5.9-r2)" != "<" ] \
 && rm -rf /var/cache/apk/*
