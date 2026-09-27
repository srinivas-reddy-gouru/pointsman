/**
 * D1: the Providers and Models nav items are ADMIN-only (the registry is
 * ADMIN-gated server-side); API keys stays visible to everyone in Connect.
 *
 * Mutation: widen the predicate in nav.ts (e.g. `visible: isOrgManager` on
 * Providers, or drop the `visible` entirely) → a non-admin sees Providers →
 * this test reddens.
 */
import { describe, expect, it } from "vitest";
import { visibleSections, visiblePages, NAV_SECTIONS } from "@/shell/nav";
import type { Me } from "@/lib/api";

const ADMIN: Me = { accountId: "a", username: "root", role: "ADMIN", orgId: null, workspaces: [] };
const TENANT_ADMIN: Me = { accountId: "b", username: "ta", role: "TENANT_ADMIN", orgId: "o1", workspaces: [] };
const MEMBER: Me = { accountId: "c", username: "m", role: "VIEWER", orgId: "o1",
  workspaces: [{ workspaceId: "w1", role: "MEMBER" }] };

const connect = NAV_SECTIONS.find((s) => s.key === "connect")!;
const labels = (me: Me) => visiblePages(connect, me).map((p) => p.label);

describe("D1 - registry nav items are ADMIN-only", () => {
  it("ADMIN sees Providers, Models, and API keys", () => {
    // Model catalog is the consumer-facing view and is NOT admin-gated, unlike the two
    // registry editors above it - a member who cannot configure a model still needs to
    // find one.
    expect(labels(ADMIN)).toEqual(
      ["Get started", "Providers", "Models", "Model catalog", "Playground", "API keys", "Import"]);
  });

  it("a TENANT_ADMIN does NOT see Providers/Models but DOES see API keys", () => {
    const seen = labels(TENANT_ADMIN);
    expect(seen).not.toContain("Providers");
    expect(seen).not.toContain("Models");
    expect(seen).toContain("API keys");
  });

  it("a workspace MEMBER does NOT see Providers/Models but DOES see API keys", () => {
    const seen = labels(MEMBER);
    expect(seen).not.toContain("Providers");
    expect(seen).not.toContain("Models");
    expect(seen).toContain("API keys");
  });

  it("the Connect section still shows for a member (not hidden wholesale)", () => {
    // visibleSections trims pages but keeps Connect because API keys survives
    const connectForMember = visibleSections(MEMBER).find((s) => s.key === "connect");
    expect(connectForMember).toBeTruthy();
    expect(connectForMember!.pages.map((p) => p.label))
      .toEqual(["Get started", "Model catalog", "Playground", "API keys"]);
  });
});
