/**
 * The typed keys client: each method hits the right path/verb, the payload is
 * snake_case on the wire, 201 bodies return, 204 revoke resolves empty — and
 * the type-level contract: IssuedKey (create/rotate) carries the raw key ONCE;
 * Key (list) has no raw-key field at all.
 *
 * Mutation: camelCase a field in lib/keys.ts (send `allowedModels`) → the
 * casing test reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { keys } from "@/lib/keys";
import { orgs } from "@/lib/orgs";
import { ApiError, setUnauthorizedHandler } from "@/lib/api";

const fetchMock = vi.fn();

function respond(status: number, body?: unknown) {
  fetchMock.mockResolvedValueOnce(
    new Response(body === undefined ? null : JSON.stringify(body), {
      status,
      headers: { "Content-Type": "application/json" },
    })
  );
}

function lastCall() {
  const [url, init] = fetchMock.mock.calls.at(-1)!;
  return {
    url: url as string,
    init: init as RequestInit,
    body: init?.body ? JSON.parse(init.body as string) : undefined,
  };
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
});
afterEach(() => {
  fetchMock.mockReset();
  vi.unstubAllGlobals();
  setUnauthorizedHandler(() => {});
});

describe("keys client", () => {
  it("list -> GET /admin/organizations/{orgId}/keys", async () => {
    respond(200, { items: [] });   // Slice 1a: the keys list is the paginated envelope
    await keys.list("org1");
    expect(lastCall().url).toBe("/admin/organizations/org1/keys?size=100");
    expect((lastCall().init.method ?? "GET").toUpperCase()).toBe("GET");
  });

  it("create -> POST with a snake_case body, returns the 201 IssuedKey (raw key present once)", async () => {
    respond(201, { id: "k1", key: "pointsman_test_RAW", key_prefix: "pointsman_test_ab12cd34" });
    const issued = await keys.create("org1", {
      kind: "service",
      label: "prod",
      allowed_models: ["gpt-4o-mini"],
      budget_usd: 25,
      rate_limit_rpm: 60,
      rate_limit_tpm: 100000,
      expires_at: null,
    });
    const { url, init, body } = lastCall();
    expect(url).toBe("/admin/organizations/org1/keys");
    expect(init.method).toBe("POST");
    const names = Object.keys(body);
    expect(names).toEqual(expect.arrayContaining([
      "label", "allowed_models", "budget_usd", "rate_limit_rpm", "rate_limit_tpm", "expires_at",
    ]));
    for (const camel of ["allowedModels", "budgetUsd", "rateLimitRpm", "rateLimitTpm", "expiresAt"]) {
      expect(names).not.toContain(camel);
    }
    expect(issued.key).toBe("pointsman_test_RAW");
  });

  it("rotate -> POST /admin/keys/{id}/rotate, returns the fresh IssuedKey", async () => {
    respond(201, { id: "k1", key: "pointsman_test_NEW", key_prefix: "pointsman_test_cd34ef56" });
    const fresh = await keys.rotate("k1");
    expect(lastCall().url).toBe("/admin/keys/k1/rotate");
    expect(lastCall().init.method).toBe("POST");
    expect(fresh.key).toBe("pointsman_test_NEW");
  });

  it("revoke -> DELETE /admin/keys/{id}, 204 resolves empty", async () => {
    respond(204);
    await expect(keys.revoke("k1")).resolves.toBeUndefined();
    expect(lastCall().url).toBe("/admin/keys/k1");
    expect(lastCall().init.method).toBe("DELETE");
  });

  it("updatePolicy -> PUT /admin/keys/{id}/policy, snake_case", async () => {
    respond(200, { id: "k1", key_prefix: "sk-pointsman-ab12" });
    await keys.updatePolicy("k1", { default_model: "gpt-4o-mini", on_denied: "block" });
    const { url, init, body } = lastCall();
    expect(url).toBe("/admin/keys/k1/policy");
    expect(init.method).toBe("PUT");
    expect(Object.keys(body)).toEqual(expect.arrayContaining(["default_model", "on_denied"]));
  });

  it("propagates ApiError on a non-2xx", async () => {
    respond(403, { error: { message: "Access denied.", type: "forbidden_error", param: null, code: null } });
    await expect(keys.list("other-org")).rejects.toBeInstanceOf(ApiError);
  });
});

describe("orgs client (org resolution for key issuance)", () => {
  it("list -> GET /admin/organizations; create -> POST with name", async () => {
    respond(200, { items: [] });   // Slice 1a: paginated roster envelope
    await orgs.list();
    expect(lastCall().url).toBe("/admin/organizations?size=100");

    respond(201, { id: "org1", name: "Acme" });
    const o = await orgs.create("Acme");
    expect(lastCall().url).toBe("/admin/organizations");
    expect(lastCall().init.method).toBe("POST");
    expect(lastCall().body).toEqual({ name: "Acme" });
    expect(o.id).toBe("org1");
  });
});
