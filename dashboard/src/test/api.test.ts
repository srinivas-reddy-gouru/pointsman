/**
 * The fetch-layer contract (P1b correctness core):
 *  1. mutating requests echo X-XSRF-TOKEN from the XSRF-TOKEN cookie — once,
 *     centrally; GETs never send it;
 *  2. a 401 turns into the unauthorized handler (→ /login redirect), so the
 *     browser's Basic dialog never gets a say — and login/me/logout opt out
 *     (a 401 there is an expected state, not an expired session);
 *  3. the P1a error envelope surfaces as ApiError{status,type,code,message}.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api, auth, ApiError, setUnauthorizedHandler } from "@/lib/api";

const fetchMock = vi.fn();

function respond(status: number, body?: unknown) {
  fetchMock.mockResolvedValueOnce(
    new Response(body === undefined ? null : JSON.stringify(body), {
      status,
      headers: { "Content-Type": "application/json" },
    })
  );
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
});

afterEach(() => {
  fetchMock.mockReset();
  vi.unstubAllGlobals();
  setUnauthorizedHandler(() => {
    if (!window.location.pathname.startsWith("/login")) window.location.assign("/login");
  });
});

function lastRequest(): { url: string; init: RequestInit } {
  const [url, init] = fetchMock.mock.calls.at(-1)!;
  return { url, init };
}

describe("CSRF echo (rule 1)", () => {
  it("echoes X-XSRF-TOKEN from the cookie on POST", async () => {
    document.cookie = "XSRF-TOKEN=tok-123; path=/";
    respond(200, { ok: true });

    await api("/admin/organizations", { method: "POST", body: { name: "Acme" } });

    const { init } = lastRequest();
    expect((init.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("tok-123");
  });

  it("echoes on DELETE too - every mutating verb, no per-call opt-in", async () => {
    document.cookie = "XSRF-TOKEN=tok-del; path=/";
    respond(204);

    await api("/admin/apps/x/members/y", { method: "DELETE" });

    const { init } = lastRequest();
    expect((init.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("tok-del");
  });

  it("never sends the token on GET (reads are CSRF-exempt server-side)", async () => {
    document.cookie = "XSRF-TOKEN=tok-get; path=/";
    respond(200, {});

    await api("/admin/organizations");

    const { init } = lastRequest();
    expect((init.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBeUndefined();
  });

  it("rides the session cookie: credentials is same-origin, never omit/include", async () => {
    respond(200, {});
    await api("/admin/organizations");
    expect(lastRequest().init.credentials).toBe("same-origin");
  });
});

describe("401 handling (rule 2 - the redirect, never the Basic dialog)", () => {
  it("a 401 on a normal call invokes the unauthorized handler and throws", async () => {
    const redirected = vi.fn();
    setUnauthorizedHandler(redirected);
    respond(401, { error: { message: "x", type: "authentication_error", param: null, code: null } });

    await expect(api("/admin/organizations")).rejects.toBeInstanceOf(ApiError);
    expect(redirected).toHaveBeenCalledOnce();
  });

  it("the response body is CONSUMED by the wrapper - callers never see a raw 401 Response (nothing for a browser dialog to ride on)", async () => {
    const redirected = vi.fn();
    setUnauthorizedHandler(redirected);
    respond(401);

    const outcome = await api("/admin/keys").catch((e) => e);
    expect(outcome).toBeInstanceOf(ApiError);
    expect((outcome as ApiError).status).toBe(401);
  });

  it("login's 401 does NOT redirect - bad credentials is an expected state", async () => {
    const redirected = vi.fn();
    setUnauthorizedHandler(redirected);
    respond(401, {
      error: { message: "Invalid username or password.", type: "authentication_error", param: null, code: "invalid_credentials" },
    });

    const err = await auth.login("u", "wrong").catch((e) => e as ApiError);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).code).toBe("invalid_credentials");
    expect(redirected).not.toHaveBeenCalled();
  });

  it("the /me boot probe's 401 does not redirect (no login loop)", async () => {
    const redirected = vi.fn();
    setUnauthorizedHandler(redirected);
    respond(401);

    await expect(auth.me()).rejects.toBeInstanceOf(ApiError);
    expect(redirected).not.toHaveBeenCalled();
  });
});

describe("the error envelope (rule 3)", () => {
  it("surfaces P1a's {error:{message,type,code}} as ApiError fields", async () => {
    respond(403, {
      error: { message: "Access denied.", type: "forbidden_error", param: null, code: null },
    });

    const err = await api("/admin/organizations", { method: "POST", body: {} }).catch((e) => e as ApiError);
    expect(err).toMatchObject({ status: 403, message: "Access denied.", type: "forbidden_error" });
  });

  it("a 204 resolves to undefined (logout contract)", async () => {
    document.cookie = "XSRF-TOKEN=t; path=/";
    respond(204);
    await expect(auth.logout()).resolves.toBeUndefined();
    // and logout, being a session-riding POST, carried the token
    expect((lastRequest().init.headers as Record<string, string>)["X-XSRF-TOKEN"]).toBe("t");
  });
});
