import type { Plugin } from "vite";
import * as F from "./fixtures";

/**
 * A dev-only Vite middleware that answers the control-plane API from fixtures.
 *
 * <p>Enabled by `npm run dev:mock` (VITE_MOCK=1) and by nothing else - it is a `configureServer`
 * hook, so it cannot reach a production build even by accident. With it on, the proxy to
 * localhost:8080 is bypassed and the dashboard runs with no gateway, no Postgres, no Redis and no
 * policy service.
 *
 * <p>Why it exists: reviewing a UI change should not require booting four processes, and when
 * another session already holds those ports it is not merely inconvenient but impossible.
 *
 * <p>An unmatched /admin path returns an EMPTY PAGE ENVELOPE rather than a 404. A 404 would send
 * the client's error path down a route the reviewer did not come to look at; an empty page renders
 * the designed empty state, which is a thing worth seeing anyway.
 */
export function mockApi(): Plugin {
  return {
    name: "pointsman-mock-api",
    apply: "serve",
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const url = (req.url ?? "").split("?")[0];
        // /admin-area/** are the SPA's OWN routes (the hierarchy drill), not API. The real vite
        // proxy carves them out with a bypass for the same reason; without this the mock answers
        // a page navigation with JSON and the browser renders the envelope as text.
        if (url === "/admin-area" || url.startsWith("/admin-area/")) return next();
        if (!url.startsWith("/admin") && !url.startsWith("/v1")) return next();

        const send = (body: unknown, status = 200) => {
          res.statusCode = status;
          res.setHeader("Content-Type", "application/json");
          res.end(JSON.stringify(body));
        };

        // Auth: always an ADMIN, so every nav section is reachable for review.
        if (url === "/admin/auth/me") return send(F.ME);
        if (url === "/admin/auth/login") return send(F.ME);
        if (url === "/admin/auth/logout") { res.statusCode = 204; return res.end(); }

        if (url === "/admin/control/effective") return send(F.CONTROL_EFFECTIVE);
        if (url === "/admin/ops/decisions") return send(F.DECISIONS);
        if (url === "/admin/bandit/state") return send(F.BANDIT_STATE);
        if (url === "/admin/ops/convergence") return send(F.CONVERGENCE);
        if (url === "/admin/registry/providers") return send(F.PROVIDERS);
        if (url === "/admin/registry/models") return send(F.MODELS);
        if (url === "/admin/registry/export") {
          return send({ providers: F.PROVIDERS, models: F.MODELS });
        }
        if (url === "/admin/observe/metrics/overview") return send(F.METRICS_OVERVIEW);
        if (url === "/admin/observe/requests") return send(F.REQUESTS);

        // ── the scope tree ──
        if (url === "/admin/users") {
          // POST creates; the mock echoes an account so the page can grant against its id.
          if (req.method === "POST") {
            return send({ id: `acc-${Math.random().toString(36).slice(2, 8)}`,
              username: "created", role: "VIEWER", enabled: true }, 201);
          }
          return send(F.ACCOUNTS);
        }
        if (url === "/admin/organizations") return send(F.ORGANIZATIONS);
        if (/^\/admin\/scopes\/[^/]+\/grants$/.test(url) && req.method === "POST") {
          return send({ id: "g-new", principal_id: "acc-new", scope_id: "sc-acme",
            role: "VIEWER", expires_at: null, granted_by: "acc-dev",
            created_at: new Date().toISOString() }, 201);
        }
        if (url === "/admin/scopes/root") return send(F.SCOPE_ROOT);
        if (/^\/admin\/scopes\/[^/]+\/tree$/.test(url)) return send(F.SCOPE_TREE);
        if (/^\/admin\/scopes\/[^/]+\/grants$/.test(url)) {
          return send(F.grantsFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/limits\/preview$/.test(url)) {
          return send(F.limitsPreviewFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/policy$/.test(url)) {
          return send(F.policyFor(url.split("/")[3]));
        }
        if (/^\/admin\/scopes\/[^/]+\/policy\/preview$/.test(url)) {
          return send(F.policyPreviewFor(url.split("/")[3]));
        }

        // The import dry-run: enough of a plan to exercise all four row states.
        if (url === "/admin/registry/import") {
          return send({
            dry_run: true, applied: false, registry_version: 41,
            plan: {
              creates: 1, updates: 1, unchanged: 1, errors: 1,
              entries: [
                { kind: "provider", key: "openai", action: "UNCHANGED", diff: null,
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "openai/gpt-4o", action: "UPDATE",
                  diff: { input_per1k: { from: 0.005, to: 0.0045 } },
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "openai/gpt-4o-nano", action: "CREATE", diff: null,
                  message: null, suggestion: null, warnings: null },
                { kind: "model", key: "mystery/x", action: "ERROR", diff: null,
                  message: "unknown provider_name 'mystery'",
                  suggestion: "declare the provider in this file, or create it under Connect first",
                  warnings: null },
              ],
            },
          });
        }

        // Everything else: the shared empty page envelope, so a page renders its empty state.
        return send({ items: [], page: 0, size: 25, total_items: 0, total_pages: 0 });
      });
    },
  };
}
