/**
 * Slice 1a shape-change guard. GET /admin/organizations and .../keys became the paginated
 * {items,…} envelope. The org/key PICKER clients (orgs.list, keys.list) keep their T[] contract
 * by unwrapping the first page — the four consumers (Connect keys, Budgets, Requests, Analytics)
 * rely on that array. This is the pin the live walkthrough surfaced was missing.
 *
 *  · M-LIST-UNWRAP: orgs.list / keys.list return the items ARRAY, never the {items} page object.
 *    Mutation: return the raw page → Array.isArray fails → red (and the org pickers go blank).
 */
import { afterEach, describe, expect, it, vi } from "vitest";
import { orgs } from "@/lib/orgs";
import { keys } from "@/lib/keys";

function pageResponse(items: unknown[]) {
  return new Response(
    JSON.stringify({ items, page: 0, size: 100, total_items: items.length, total_pages: 1 }),
    { headers: { "Content-Type": "application/json" } },
  );
}
afterEach(() => vi.unstubAllGlobals());

describe("list clients unwrap the paginated envelope", () => {
  it("M-LIST-UNWRAP: orgs.list returns the items array, not the page object", async () => {
    vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(pageResponse([{ id: "o1", name: "Acme" }]))));
    const r = await orgs.list();
    expect(Array.isArray(r)).toBe(true);
    expect(r[0].id).toBe("o1");
  });

  it("M-LIST-UNWRAP: keys.list returns the items array", async () => {
    vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(pageResponse([{ id: "k1", key_prefix: "sk-pointsman-x" }]))));
    const r = await keys.list("o1");
    expect(Array.isArray(r)).toBe(true);
    expect(r[0].id).toBe("k1");
  });

  it("the picker fetch carries a bounded size (never an unbounded list)", async () => {
    let calledUrl = "";
    vi.stubGlobal("fetch", vi.fn((url: string) => { calledUrl = String(url); return Promise.resolve(pageResponse([])); }));
    await orgs.list();
    expect(calledUrl).toContain("size=100");
  });
});
