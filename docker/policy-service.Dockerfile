# syntax=docker/dockerfile:1
FROM python:3.12-slim AS base
WORKDIR /app

ARG UV_VERSION=0.13.9
RUN pip install "uv==${UV_VERSION}" --no-cache-dir

COPY policy-service/pyproject.toml policy-service/uv.lock ./
COPY policy-service/policy_service policy_service/

RUN uv sync --frozen --no-dev --no-editable \
    && /usr/local/bin/python -m pip uninstall -y uv pip
ENV PATH="/app/.venv/bin:$PATH"

RUN adduser --system --no-create-home pointsman \
    && mkdir /data && chown pointsman /data
# Refresh vendor security packages before final hardening; record resolved versions in the release SBOM.
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/*
# Application containers never need setuid/setgid helpers. Remove privilege bits
# from regular runtime files, retaining package records and runtime libraries.
# This reduces local privilege escalation paths; it does not patch OS CVEs.
RUN find /usr /bin /sbin -xdev -type f -perm /6000 -exec chmod a-s {} +
USER pointsman

# The bandit's sqlite state lives on a volume: /app is read-only to the service user, and
# learner state that vanished on every restart would silently reset exploration.
ENV BANDIT_DB_PATH=/data/bandit_state.db

EXPOSE 8081

# ONE worker, by invariant (CLAUDE.md #7): the posteriors (ThompsonRegistry._samplers) and the
# /policy/parameters version counter are per-process, so two workers would hold divergent
# beliefs and serve inconsistent parameter versions. The explicit --workers 1 makes uvicorn
# ignore WEB_CONCURRENCY here; the service also refuses to start if that variable is above one,
# so a launch path without this flag (a bare `uvicorn`) fails loudly instead of running split.
CMD ["uvicorn", "policy_service.main:app", "--host", "0.0.0.0", "--port", "8081", "--workers", "1"]
