/**
 * The typed registry client: each method hits the right path/verb/body,
 * 201/204 handled, ApiError propagates — and the CASING contract, which is the
 * load-bearing one here: provider payloads AND model payloads are snake_case
 * on the wire (the model DTOs were unified — no camelCase remains).
 *
 * Mutation: snake_case a model field back to camelCase in lib/registry.ts (e.g.
 * send `providerName` instead of `provider_name`) → the casing test reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { providers, models } from "@/lib/registry";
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
  return { url: url as string, init: init as RequestInit, body: init?.body ? JSON.parse(init.body as string) : undefined };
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

describe("providers client", () => {
  it("list -> GET /admin/registry/providers", async () => {
    respond(200, []);
    await providers.list();
    const { url, init } = lastCall();
    expect(url).toBe("/admin/registry/providers");
    expect((init.method ?? "GET").toUpperCase()).toBe("GET");
  });

  it("create -> POST, returns the 201 body", async () => {
    respond(201, { id: "p1", name: "deepseek" });
    const p = await providers.create({ name: "deepseek", adapter_type: "openai_compatible", enabled: false });
    expect(lastCall().url).toBe("/admin/registry/providers");
    expect(lastCall().init.method).toBe("POST");
    expect(p.id).toBe("p1");
  });

  it("update -> PUT /{id}", async () => {
    respond(200, { id: "p1" });
    await providers.update("p1", { name: "deepseek", adapter_type: "openai_compatible", enabled: true });
    expect(lastCall().url).toBe("/admin/registry/providers/p1");
    expect(lastCall().init.method).toBe("PUT");
  });

  it("remove -> DELETE, 204 resolves to undefined", async () => {
    respond(204);
    await expect(providers.remove("p1")).resolves.toBeUndefined();
    expect(lastCall().init.method).toBe("DELETE");
  });

  it("probe -> POST /{id}/probe with the model query param encoded", async () => {
    respond(200, { id: "p1", probe_status: "ok" });
    await providers.probe("p1", "gpt-4o");
    expect(lastCall().url).toBe("/admin/registry/providers/p1/probe?model=gpt-4o");
    expect(lastCall().init.method).toBe("POST");
  });

  it("provider payload is snake_case on the wire", async () => {
    respond(201, {});
    await providers.create({
      name: "x", adapter_type: "openai_compatible", base_url: "http://h",
      credential_ref: "env:K", timeout_ms: 5000, enabled: true,
    });
    const keys = Object.keys(lastCall().body);
    expect(keys).toEqual(expect.arrayContaining(["adapter_type", "base_url", "credential_ref", "timeout_ms"]));
    expect(keys).not.toContain("adapterType");
    expect(keys).not.toContain("baseUrl");
  });

  it("propagates ApiError on a non-2xx", async () => {
    respond(403, { error: { message: "Access denied.", type: "forbidden_error", param: null, code: null } });
    await expect(providers.list()).rejects.toBeInstanceOf(ApiError);
  });
});

describe("models client", () => {
  it("list/create/update/remove hit the right path+verb", async () => {
    respond(200, []); await models.list();
    expect(lastCall().url).toBe("/admin/registry/models");

    respond(201, { id: "m1" });
    await models.create({ provider_name: "openai", model_id: "gpt-4o", enabled: true });
    expect(lastCall().init.method).toBe("POST");

    respond(200, { id: "m1" });
    await models.update("m1", { provider_name: "openai", model_id: "gpt-4o", enabled: false });
    expect(lastCall().url).toBe("/admin/registry/models/m1");
    expect(lastCall().init.method).toBe("PUT");

    respond(204);
    await models.remove("m1");
    expect(lastCall().init.method).toBe("DELETE");
  });

  it("MODEL payload is snake_case on the wire (the unified casing - no camelCase remnant)", async () => {
    respond(201, {});
    await models.create({
      provider_name: "openai", model_id: "gpt-4o",
      input_per1k: 0.0025, output_per1k: 0.01, context_window: 128000, max_output: 4096,
      fallback_model: "gpt-4o-mini", routing_patterns: ["^gpt-4o"], lifecycle: "ACTIVE", enabled: true,
    });
    const keys = Object.keys(lastCall().body);
    // the fields that used to be camelCase must now be snake_case
    expect(keys).toEqual(expect.arrayContaining([
      "provider_name", "model_id", "input_per1k", "output_per1k",
      "context_window", "max_output", "fallback_model", "routing_patterns",
    ]));
    for (const camel of ["providerName", "modelId", "inputPer1k", "outputPer1k",
      "contextWindow", "maxOutput", "fallbackModel", "routingPatterns"]) {
      expect(keys).not.toContain(camel);
    }
  });
});
