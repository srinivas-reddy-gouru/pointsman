# syntax=docker/dockerfile:1
FROM python:3.12.16-alpine3.24@sha256:c5ba3deef00c7758561a0f03c26f44f10589263d40e732b8748e0d1f38f6dd89 AS builder
WORKDIR /app
RUN apk add --no-cache build-base linux-headers && pip install --no-cache-dir uv==0.13.9
ENV UV_CONCURRENT_BUILDS=1
RUN apk info -vv > /build-toolchain.txt
COPY policy-service/pyproject.toml policy-service/uv.lock ./
COPY policy-service/policy_service ./policy_service
RUN uv sync --frozen --no-dev --no-editable --no-build-package numpy --no-build-package scipy -Ccompile-args=-j4 --no-build-package psycopg2-binary
RUN UV_PROJECT_ENVIRONMENT=/test/.venv uv sync --frozen --extra dev --no-editable --no-build-package numpy --no-build-package scipy -Ccompile-args=-j4 --no-build-package psycopg2-binary
FROM python:3.12.16-alpine3.24@sha256:c5ba3deef00c7758561a0f03c26f44f10589263d40e732b8748e0d1f38f6dd89 AS runtime
RUN apk upgrade --no-cache && apk add --no-cache libstdc++ libgomp  && adduser -D -H -u 100 -G nogroup pointsman  && mkdir /data && chown 100:65534 /data  && python -m pip uninstall -y pip  && find /usr /bin /sbin -xdev -type f \( -perm -4000 -o -perm -2000 \) -exec chmod a-s {} +
WORKDIR /app
COPY --from=builder /app/.venv /app/.venv
COPY policy-service/policy_service /app/policy_service
ENV PATH="/app/.venv/bin:$PATH" BANDIT_DB_PATH=/data/bandit_state.db
USER 100:65534
RUN python -c "import numpy,scipy,sklearn,psycopg2,sqlite3,policy_service.main; print(sqlite3.sqlite_version)"
EXPOSE 8081
CMD ["uvicorn","policy_service.main:app","--host","0.0.0.0","--port","8081","--workers","1"]
FROM runtime AS tests
COPY --from=builder /test/.venv /test/.venv
COPY policy-service /work/policy-service
COPY gateway/src /work/gateway/src
ENV PYTHONPATH=/app/.venv/lib/python3.12/site-packages PYTHONDONTWRITEBYTECODE=1 BANDIT_DB_PATH=/tmp/learner-test.db
WORKDIR /work/policy-service
ENTRYPOINT ["/test/.venv/bin/python"]
CMD ["-m","pytest","-q","-p","no:cacheprovider","--junitxml=/results/results.xml"]

# Default builds ship the tested runtime, never the test-only environment.
FROM runtime AS production
