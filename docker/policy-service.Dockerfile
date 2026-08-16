# syntax=docker/dockerfile:1
FROM python:3.12-slim AS base
WORKDIR /app

RUN pip install uv --no-cache-dir

COPY policy-service/pyproject.toml pyproject.toml
COPY policy-service/policy_service policy_service/

RUN uv pip install --system --no-cache .

RUN adduser --system --no-create-home pointsman \
    && mkdir /data && chown pointsman /data
USER pointsman

# The bandit's sqlite state lives on a volume: /app is read-only to the service user, and
# learner state that vanished on every restart would silently reset exploration.
ENV BANDIT_DB_PATH=/data/bandit_state.db

EXPOSE 8081

# ONE worker, by invariant (CLAUDE.md #7): the bandit's in-flight decision map and sampler
# state are process-local, so a second worker silently drops the rewards routed to it and the
# bandit never learns. WEB_CONCURRENCY stays 1 until that state moves to Redis (v0.2).
CMD ["uvicorn", "policy_service.main:app", "--host", "0.0.0.0", "--port", "8081", "--workers", "1"]
