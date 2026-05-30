# syntax=docker/dockerfile:1
FROM python:3.12-slim AS base
WORKDIR /app

RUN pip install uv --no-cache-dir

COPY policy-service/pyproject.toml pyproject.toml
COPY policy-service/policy_service policy_service/

RUN uv pip install --system --no-cache .

RUN adduser --system --no-create-home illg
USER illg

EXPOSE 8081

CMD ["uvicorn", "policy_service.main:app", "--host", "0.0.0.0", "--port", "8081", "--workers", "2"]
