FROM postgres@sha256:9d9e487c1bd6413c52ccb3c02f46c8e37fa1e1d1a32a84519eb4e68d0ad1da30
RUN apk upgrade --no-cache \
 && v="$(apk info -v libxml2 | sed -n 's/^libxml2-//p')" \
 && [ -n "$v" ] && [ "$(apk version -t "$v" 2.13.9-r5)" != "<" ] \
 && rm -rf /var/cache/apk/*
