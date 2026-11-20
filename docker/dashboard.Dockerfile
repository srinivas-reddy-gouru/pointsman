# Gateway UI — multi-stage: node builds the static bundle, nginx serves it.
# No Node runtime in production; no runtime network dependencies (fonts and
# every asset are bundled — the air-gapped/self-host rule).

FROM node:22-alpine AS build
WORKDIR /app
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

FROM nginx:1.30.7-alpine
# Apply security updates to the resolved base before sealing the release image.
RUN apk upgrade --no-cache
COPY docker/dashboard-nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
