/**
 * THE fetch layer (P1b correctness core) — every control-plane call goes
 * through here, so the two auth rules are enforced ONCE, not per-call:
 *
 *  1. CSRF echo — mutating requests carry `X-XSRF-TOKEN` read from the
 *     readable `XSRF-TOKEN` cookie (P1a's CookieCsrfTokenRepository). The
 *     backend demands it exactly when the request rides the session cookie.
 *
 *  2. 401 ⇒ session expired ⇒ redirect to /login. The SPA never surfaces the
 *     browser's Basic-auth dialog: `credentials: "same-origin"` rides the
 *     session cookie, and any 401 is consumed here and turned into a clean
 *     client-side redirect.
 *
 * Error shape: P1a always returns the OpenAI-style envelope
 * `{"error": {"message", "type", "param", "code"}}` — surfaced as ApiError.
 *
 * Serialization note (ruled, do NOT "fix" here): /admin/auth/* payloads are
 * camelCase — THE one exception; every other /admin/** endpoint is snake_case
 * (the model DTOs were unified in the casing commit, pinned server-side by
 * RegistryModelWireFormatTest). Types encode each endpoint honestly — no case
 * normalization in this wrapper (it would hide the exception and confuse
 * debugging against the real API).
 */

const CSRF_COOKIE = "XSRF-TOKEN";
const CSRF_HEADER = "X-XSRF-TOKEN";
const MUTATING = new Set(["POST", "PUT", "PATCH", "DELETE"]);

/** The backend's error envelope, thrown for every non-2xx response. */
export class ApiError extends Error {
  readonly status: number;
  readonly type: string | null;
  readonly code: string | null;

  constructor(status: number, message: string, type: string | null, code: string | null) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.type = type;
    this.code = code;
  }
}

export function readCookie(name: string): string | null {
  const match = document.cookie
    .split("; ")
    .find((c) => c.startsWith(name + "="));
  return match ? decodeURIComponent(match.substring(name.length + 1)) : null;
}

/**
 * Where a dead session sends the user. Injectable so tests assert the
 * redirect without a real navigation; default is a hard assign to /login
 * (a full reload intentionally clears any stale in-memory state).
 */
let onUnauthorized: () => void = () => {
  if (!window.location.pathname.startsWith("/login")) {
    window.location.assign("/login");
  }
};

export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler;
}

export interface ApiOptions {
  method?: string;
  body?: unknown;
  /**
   * Login and /me probe opt out of the redirect: a 401 there is an expected
   * state (bad credentials / not signed in yet), not an expired session.
   */
  redirectOn401?: boolean;
}

export async function api<T>(path: string, options: ApiOptions = {}): Promise<T> {
  const method = (options.method ?? "GET").toUpperCase();
  const headers: Record<string, string> = { Accept: "application/json" };

  if (options.body !== undefined) {
    headers["Content-Type"] = "application/json";
  }

  // Rule 1 — the CSRF echo, once, centrally.
  if (MUTATING.has(method)) {
    const token = readCookie(CSRF_COOKIE);
    if (token) headers[CSRF_HEADER] = token;
  }

  const response = await fetch(path, {
    method,
    headers,
    credentials: "same-origin", // ride the session cookie; never send cross-origin
    body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
  });

  // Rule 2 — a dead session is a redirect, not an error dialog.
  if (response.status === 401 && (options.redirectOn401 ?? true)) {
    onUnauthorized();
    throw new ApiError(401, "Session expired.", "authentication_error", null);
  }

  if (response.status === 204) {
    return undefined as T;
  }

  const payload = await response.json().catch(() => null);

  if (!response.ok) {
    const err = payload?.error;
    throw new ApiError(
      response.status,
      err?.message ?? `Request failed (${response.status})`,
      err?.type ?? null,
      err?.code ?? null
    );
  }

  return payload as T;
}

/* ── the P1a auth contract (camelCase — see the serialization note above) ── */

export type OrgRole = "ADMIN" | "TENANT_ADMIN" | "VIEWER";
export type WorkspaceRole = "WORKSPACE_ADMIN" | "MEMBER";

export interface WorkspaceMembership {
  workspaceId: string;
  role: WorkspaceRole;
}

export interface Me {
  accountId: string;
  username: string;
  role: OrgRole;
  orgId: string | null;
  workspaces: WorkspaceMembership[];
}

export const auth = {
  /** 401 here means bad credentials (opaque by design) — no redirect. */
  login: (username: string, password: string) =>
    api<Me>("/admin/auth/login", {
      method: "POST",
      body: { username, password },
      redirectOn401: false,
    }),

  /** 401 here means "not signed in" — the boot probe, no redirect loop. */
  me: () => api<Me>("/admin/auth/me", { redirectOn401: false }),

  logout: () => api<void>("/admin/auth/logout", { method: "POST", redirectOn401: false }),
};
