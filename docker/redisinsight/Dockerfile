FROM redis/redisinsight@sha256:20f1c285583516d7cd169c731a6ed60444e813d41918238d096154215752b5a6 AS dependencies
USER root
WORKDIR /patched
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts --omit=dev --no-audit --no-fund

FROM redis/redisinsight@sha256:20f1c285583516d7cd169c731a6ed60444e813d41918238d096154215752b5a6
USER root
RUN apk upgrade --no-cache && rm -rf /usr/local/lib/node_modules/npm /opt/yarn-v1.22.22 && rm -f /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/yarn /usr/local/bin/yarnpkg
COPY --from=dependencies /patched/node_modules /opt/pointsman-ri-deps/node_modules
COPY package.json package-lock.json /opt/pointsman-ri-deps/
RUN cd /usr/src/app/redisinsight/api/node_modules && \
    rm -rf broadcast-channel/node_modules/@babel/runtime qs typeorm/node_modules/glob typeorm/node_modules/minimatch && \
    ln -s /opt/pointsman-ri-deps/node_modules/@babel/runtime broadcast-channel/node_modules/@babel/runtime && \
    ln -s /opt/pointsman-ri-deps/node_modules/qs qs && \
    ln -s /opt/pointsman-ri-deps/node_modules/glob typeorm/node_modules/glob && \
    ln -s /opt/pointsman-ri-deps/node_modules/minimatch typeorm/node_modules/minimatch
COPY patch-file-type.cjs /tmp/patch-file-type.cjs
RUN node /tmp/patch-file-type.cjs && rm /tmp/patch-file-type.cjs
USER node
