/**
 * M-NAV-NO-DEAD-ITEMS (UI-honesty cleanup) — every nav path resolves to a REAL page. A nav item that
 * leads to a placeholder is a lying control on the app's most visible surface (the 1a-era Accounts /
 * Audit log / Learning items lived that way for the whole arc). Asserted against App's PAGES map — not
 * a hardcoded list — so a future nav entry added without a page goes red here, structurally.
 * Mutation: re-add a nav entry with no PAGES mapping → red.
 */
import { describe, expect, it } from "vitest";
import { NAV_SECTIONS } from "@/shell/nav";
import { PAGES } from "@/routes";

describe("M-NAV-NO-DEAD-ITEMS", () => {
  it("every nav path has a real page in PAGES (no placeholder-backed nav items)", () => {
    const dead = NAV_SECTIONS.flatMap((s) => s.pages)
      .map((p) => p.path)
      .filter((path) => PAGES[path] === undefined);
    expect(dead, `nav items without a page (build the page or drop the item): ${dead.join(", ")}`)
      .toEqual([]);
  });

  it("the drill's nested routes are the only nav-external paths (sanity: PAGES has no orphans a nav item should carry)", () => {
    // Every PAGES key is either a nav item or the role-scoped root's target — PAGES entries that no
    // nav item points at would be reachable only by URL (the reverse lie: a page without a door).
    const navPaths = new Set(NAV_SECTIONS.flatMap((s) => s.pages).map((p) => p.path));
    const orphans = Object.keys(PAGES).filter((path) => !navPaths.has(path));
    expect(orphans, `pages without a nav item: ${orphans.join(", ")}`).toEqual([]);
  });
});
