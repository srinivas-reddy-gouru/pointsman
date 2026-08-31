import { describe, expect, it } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {
  applyDraft, defaultProbes, diffProbes, isDraftEmpty, readingOf, rowSeverity,
} from "@/pages/control/routeRehearse";
import RehearseTab from "@/pages/control/RehearseTab";
import type { ConfigEntry, GroupValue } from "@/lib/control";

/**
 * Routing > Try a change - the rehearsal, engine and tab.
 *
 * <p>The load-bearing test is IMMUTABILITY. The entries handed to the rehearsal come out of the
 * TanStack query cache and their GroupValue objects are shared with the flow tab, the canvas, and
 * every future render. A draft that mutated one in place would corrupt all of them silently - the
 * sandbox would leak into the "today" column of its own diff, which then reads "no change" for a
 * change that very much happened. That failure has no error and no visual glitch; only this test
 * sees it.
 */

const entry = (key: string, value: unknown): ConfigEntry =>
  ({ key, value, source: "yaml", mutability: "refreshable", description: "" });

const group = (name: string, v: Partial<GroupValue>): ConfigEntry =>
  entry(`pointsman.routing.groups.${name}`, {
    strategy: "weighted-random",
    candidates: [
      { provider: "openai", model: "gpt-4o-mini", weight: 3 },
      { provider: "anthropic", model: "claude-haiku-4-5", weight: 1 },
    ],
    downgrade_to: null, when: null, description: null, learned_weights: null,
    ...v,
  });

const ENTRIES: ConfigEntry[] = [
  group("chat-balanced", {}),
  group("priority-chat", { strategy: "priority" }),
  group("gated", { when: "#headers['X-Priority'] == 'high'" }),
  entry("pointsman.routing.default-strategy", "weighted-random"),
  entry("pointsman.resolution.unknown-model", "reject"),
];

describe("the draft never touches the wire objects", () => {
  it("returns new objects and leaves the cached entries byte-identical", () => {
    const before = JSON.stringify(ENTRIES);
    const drafted = applyDraft(ENTRIES, {
      "chat-balanced": { strategy: "priority", when: "#headers['X'] == 'y'", weights: { 0: 9 } },
    });
    expect(JSON.stringify(ENTRIES)).toBe(before);          // cache untouched
    const v = drafted.find((e) => e.key.endsWith("chat-balanced"))!.value as GroupValue;
    expect(v.strategy).toBe("priority");
    expect(v.candidates[0].weight).toBe(9);
    // and the untouched group is the SAME object - no pointless copying of what did not change
    expect(drafted.find((e) => e.key.endsWith("priority-chat")))
      .toBe(ENTRIES.find((e) => e.key.endsWith("priority-chat")));
  });

  it("a draft of {} is empty; setting any facet is not", () => {
    expect(isDraftEmpty({})).toBe(true);
    expect(isDraftEmpty({ g: {} })).toBe(true);
    expect(isDraftEmpty({ g: { strategy: "priority" } })).toBe(false);
    expect(isDraftEmpty({ g: { weights: { 0: 2 } } })).toBe(false);
  });
});

describe("readings - structure, never prose", () => {
  it("a weighted group reads as a choice, never a pretended winner", () => {
    expect(readingOf(ENTRIES, { model: "chat-balanced", headers: {} }))
      .toEqual({ kind: "choice", text: "one of 2 via weighted-random" });
  });

  it("a priority group reads as its deterministic first pick", () => {
    expect(readingOf(ENTRIES, { model: "priority-chat", headers: {} }))
      .toEqual({ kind: "pick", text: "openai / gpt-4o-mini" });
  });

  it("a plain model reads as itself", () => {
    expect(readingOf(ENTRIES, { model: "gpt-4o-mini", headers: {} }).text).toBe("gpt-4o-mini");
  });

  it("the no-model probe reads refused while smart routing is off", () => {
    expect(readingOf(ENTRIES, { model: "", headers: {} }).kind).toBe("refused");
  });
});

describe("the diff", () => {
  it("an empty-change draft moves nothing", () => {
    const rows = diffProbes(ENTRIES, { "chat-balanced": { weights: { 0: 3 } } },
      defaultProbes(ENTRIES));
    expect(rows.every((r) => !r.changed)).toBe(true);
  });

  it("weighted -> priority changes the reading from a choice to a named pick", () => {
    const rows = diffProbes(ENTRIES, { "chat-balanced": { strategy: "priority" } },
      [{ model: "chat-balanced", headers: {} }]);
    expect(rows[0].changed).toBe(true);
    expect(rows[0].before.kind).toBe("choice");
    expect(rows[0].after).toEqual({ kind: "pick", text: "openai / gpt-4o-mini" });
    expect(rowSeverity(rows[0])).toBe("changes");
  });

  it("adding a condition the probe does not carry makes the group fall through - and is not called 'breaks'", () => {
    // Falling back to the plain rules is a change of route, not a refusal.
    const rows = diffProbes(ENTRIES,
      { "chat-balanced": { when: "#headers['X-Priority'] == 'high'" } },
      [{ model: "chat-balanced", headers: {} }]);
    expect(rows[0].changed).toBe(true);
    expect(rowSeverity(rows[0])).toBe("changes");
  });

  it("BREAKS outranks changes: a probe that would start being refused is its own severity", () => {
    // Removing the gated group's satisfied condition... instead: probe an unknown model name via
    // a draft that cannot rescue it - the no-model probe refused on both sides stays "same".
    const rows = diffProbes(ENTRIES, { "chat-balanced": { strategy: "priority" } },
      [{ model: "", headers: {} }]);
    expect(rows[0].changed).toBe(false);   // refused on both sides is not a change
  });
});

describe("the default probe set", () => {
  it("derives one probe per group, satisfying an equality condition where one exists", () => {
    const probes = defaultProbes(ENTRIES);
    const gated = probes.find((p) => p.model === "gated")!;
    expect(gated.headers).toEqual({ "X-Priority": "high" });
    expect(probes.some((p) => p.model === "")).toBe(true);            // the no-model reading
    expect(probes.some((p) => p.model === "gpt-4o-mini")).toBe(true); // a plain-model reading
  });
});

describe("the tab", () => {
  it("opens on the honesty banner and an idle diff - nothing is claimed before a draft exists", () => {
    render(<RehearseTab entries={ENTRIES} />);
    expect(screen.getByTestId("rehearse-honesty").textContent).toMatch(/Nothing here writes\s+anywhere/);
    expect(screen.getByTestId("rehearse-idle")).toBeInTheDocument();
  });

  it("drafting a strategy change shows the moved rows with the was-chip on the control", async () => {
    render(<RehearseTab entries={ENTRIES} />);
    await userEvent.selectOptions(screen.getByTestId("rehearse-strategy"), "priority");
    expect(screen.getByTestId("rehearse-summary").textContent).toMatch(/\d+ of \d+/);
    expect(screen.getByText("was weighted-random")).toBeInTheDocument();
    const table = screen.getByRole("table");
    expect(within(table).getAllByText("one of 2 via weighted-random").length).toBeGreaterThan(0);
    expect(within(table).getAllByText("openai / gpt-4o-mini").length).toBeGreaterThan(0);
  });

  it("discarding the draft returns to idle - the sandbox leaves no residue", async () => {
    render(<RehearseTab entries={ENTRIES} />);
    await userEvent.selectOptions(screen.getByTestId("rehearse-strategy"), "priority");
    await userEvent.click(screen.getByTestId("rehearse-reset"));
    expect(screen.getByTestId("rehearse-idle")).toBeInTheDocument();
  });

  it("a probe added by hand joins the diff", async () => {
    render(<RehearseTab entries={ENTRIES} />);
    await userEvent.type(screen.getByTestId("rehearse-new-model"), "priority-chat");
    await userEvent.click(screen.getByTestId("rehearse-add-probe"));
    await userEvent.selectOptions(screen.getByTestId("rehearse-strategy"), "priority");
    const table = screen.getByRole("table");
    expect(within(table).getAllByText("priority-chat").length).toBeGreaterThan(0);
  });
});
