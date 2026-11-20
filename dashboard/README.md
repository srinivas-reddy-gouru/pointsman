# Pointsman dashboard

The React control plane for connecting providers, managing access and budgets, inspecting
requests, and understanding outcome-learning routing. Uses React 19, TypeScript, Vite,
TanStack Query, Tailwind 4, Radix primitives and Recharts. Fonts are served locally.

## Run against a gateway

Use Node 22. From this directory:

```bash
npm ci
npm run dev
```

Vite proxies `/admin/**` and `/v1/**` to `localhost:8080`. Sign in with a gateway dashboard
account. For the full stack, use the [gateway quickstart](../docs/tutorial/README.md).
The production dashboard runs behind the [Compose nginx configuration](../docker/dashboard-nginx.conf).

## Preview without infrastructure

```bash
npm run dev:mock -- --host 127.0.0.1
```

This development-only mode serves synthetic fixtures, automatically uses a demo administrator,
and bypasses the gateway proxy. A banner identifies sample data. It is useful for layout and
interaction review; it does not verify provider behavior, permissions, persistence or mutations.
Never use a demo screenshot as evidence of production traffic. Do not expose the development
server publicly. The mock middleware is excluded from production builds.

## Working in the dashboard

- **Connect:** configure providers and models, issue virtual keys, try Chat Completions.
- **Control:** explore settings in the Configuration studio, trace requests, rehearse routing,
  manage guardrails and limits, and probe cache matching.
- **Observe:** gateway health, organization analytics, requests and learning outcomes.
- **Admin:** organizations, scopes and people. Entries depend on the signed-in role.

Use **Find a page** to filter navigation, or **Cmd/Ctrl+K** to search pages by task.
**Page guide** explains the purpose, next actions and limits of each page.
The [Configuration studio guide](CONFIGURATION-STUDIO.md) covers local drafts, cache
experiments, budget examples, validation boundaries and the design research.

Use the studio at `/control/studio` with an administrator account. Draft export does not
apply configuration. Keep the existing dedicated editors for live budget and guardrail changes. Below 768 CSS pixels, navigation moves into a
keyboard-accessible dialog. **Skip to content** bypasses navigation for keyboard users.
Overview and Requests support pause/resume and manual refresh; Requests pauses automatic
refresh while inspecting details or browsing older pages. The displayed fetch time identifies
the last successful API response, not necessarily the age of its underlying measurements.

## Validate a change

```bash
npm run type-check
npm run lint
npm test
npm run build
```

Use the mock preview for desktop and narrow-window visual checks. Exercise errors, no-data
states, keyboard navigation, dialog dismissal and the relevant non-admin role as well as the
happy path. Keep backend integration checks separate from fixture-driven tests.

Read the [design system](DESIGN.md), [UI/UX review](../docs/project/record/dashboard-ux-review.md)
and [contribution guide](../CONTRIBUTING.md). Server authorization remains authoritative;
hiding a navigation item is not an access-control boundary.
