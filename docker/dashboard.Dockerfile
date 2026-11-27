# Gateway UI — multi-stage: node builds the static bundle, nginx serves it.
# No Node runtime in production; no runtime network dependencies (fonts and
# every asset are bundled — the air-gapped/self-host rule).

FROM node:22-alpine AS build
WORKDIR /app
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

FROM nginx:1.30.8-alpine
# Apply security updates and remove optional modules this static dashboard does not use.
# Preserve the official image's http-level conf.d layout across Alpine package upgrades.
# This removes the unnecessary
# XML/image-processing dependency chain. Require the nginx security floor explicitly.
# The check runs before the cache removal because `apk info` repopulates
# /var/cache/apk. A source build is not bit-identical to the released image: deploy by digest
# (docs/release-notes-v1.0.md).
RUN cp /etc/nginx/nginx.conf /tmp/pointsman-nginx.conf \
 && apk del nginx-module-acme nginx-module-geoip nginx-module-image-filter nginx-module-njs nginx-module-xslt \
 && apk upgrade --no-cache \
 && cp /tmp/pointsman-nginx.conf /etc/nginx/nginx.conf && rm /tmp/pointsman-nginx.conf \
 && v="$(apk info -v 2>/dev/null | sed -n 's/^nginx-\([0-9].*\)$/\1/p')" \
 && [ -n "$v" ] && [ "$(apk version -t "$v" 1.30.8-r0)" != "<" ] \
 && rm -rf /var/cache/apk/*
COPY docker/dashboard-security-headers.conf /etc/nginx/pointsman-security-headers.conf
COPY docker/dashboard-nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
