# Contributing

This project is in active development (Week 1 of 12). Contributions are welcome after Week 11 when the repo goes public.

## Development Setup

See [CLAUDE.md](CLAUDE.md) for the full prerequisite list and dev commands.

Quick start:
```bash
# Infrastructure
docker compose -f docker/docker-compose.minimal.yml up

# Gateway
cd gateway && ./mvnw spring-boot:run

# Policy service
cd policy-service && uv run uvicorn policy_service.main:app --reload --port 8081

# Dashboard
cd dashboard && npm run dev
```

## Code Style

- **Java:** standard Spring Boot conventions; no Lombok.
- **Python:** `ruff` for linting, `mypy` for types. Run `uv run ruff check .` before committing.
- **TypeScript:** strict mode, no `any`.

## Pull Request Guidelines

1. One concern per PR.
2. Include tests for new behavior.
3. Run the full CI matrix locally before opening a PR.
4. Reference the relevant week's deliverables in the PR description.

## Issue Templates

Use `.github/ISSUE_TEMPLATE/` for bug reports and feature requests.
