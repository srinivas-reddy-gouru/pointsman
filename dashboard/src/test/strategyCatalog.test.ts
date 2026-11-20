import { describe, expect, it } from "vitest";
import {
  EXTERNAL_STRATEGIES, KNOWN_STRATEGIES, LEARNING_STRATEGIES, MEASURED_STRATEGIES, STRATEGY_ALIASES,
  STRATEGY_CATALOG, STRATEGY_KIND_COPY, STRATEGY_NAMES, TASK_TYPES, availabilityFrom, canonicalStrategy,
  strategyDoc, strategyStatus, taskHint, taskModelsFrom,
} from "@/pages/control/strategyCatalog";
import { STRATEGIES as COPY } from "@/pages/control/routingCopy";
import { STRATEGIES as REHEARSE, strategyOptions } from "@/pages/control/routeRehearse";
import type { ConfigEntry } from "@/lib/control";

/**
 * ONE strategy catalog. The three lists this page used to keep drifted from each other and from
 * the backend (none knew jev; one did not know lints), which is how a wired rule came to be called
 * "not a rule Pointsman has". The Java side pins this file's names against the registry's
 * vocabulary (StrategyCatalogContractTest); this side pins that every consumer reads it.
 */
const entry = (key: string, value: unknown): ConfigEntry =>
  ({ key, value, source: "yaml", mutability: "boot", description: "" });

describe("one catalog, consumed everywhere", () => {
  it("the descriptions and the rehearsal dropdown read the same names, in the same order", () => {
    expect(COPY).toBe(STRATEGY_CATALOG);
    expect([...REHEARSE]).toEqual([...STRATEGY_NAMES]);
  });

  it("names are unique and every kind has an explanation", () => {
    expect(new Set(STRATEGY_NAMES).size).toBe(STRATEGY_NAMES.length);
    for (const s of STRATEGY_CATALOG) expect(STRATEGY_KIND_COPY[s.kind], s.name).toBeTruthy();
  });

  it("knows the two rules the old lists omitted: jev is external, lints is learning", () => {
    expect(strategyDoc("jev")?.kind).toBe("external");
    expect(strategyDoc("lints")?.kind).toBe("learning");
    expect(EXTERNAL_STRATEGIES.has("jev")).toBe(true);
    expect(LEARNING_STRATEGIES.has("lints")).toBe(true);
    expect(MEASURED_STRATEGIES).toEqual(new Set(["cost-based", "latency-based", "least-busy", "rate-limit-aware"]));
    expect(STRATEGY_NAMES).not.toContain("cost");   // aliases are yaml spellings, never catalog entries
  });

  it("yaml aliases resolve to their bean names everywhere a name is looked up (S3)", () => {
    expect(STRATEGY_ALIASES).toEqual({ cost: "cost-based", latency: "latency-based", usage: "rate-limit-aware" });
    expect(canonicalStrategy("cost")).toBe("cost-based");
    expect(canonicalStrategy("priority")).toBe("priority");
    expect(strategyDoc("usage")?.name).toBe("rate-limit-aware");
    expect(strategyStatus("cost", { "cost-based": "registered" })).toBe("registered");
    expect(strategyStatus("cost", null)).toBe("availability-unknown");
    expect(strategyOptions("cost").at(-1)).toEqual({ value: "cost", label: "cost (= cost-based)" });
  });

  it("the count is derived from the array, never typed", () => {
    expect(STRATEGY_CATALOG.length).toBe(STRATEGY_NAMES.length);
    expect(KNOWN_STRATEGIES.size).toBe(STRATEGY_CATALOG.length);
  });

  it("jev's own words say what it exports and what it cannot do", () => {
    const jev = strategyDoc("jev")!;
    expect(jev.useWhen).toMatch(/exports accepted conversation text/i);
    expect(jev.summary).toMatch(/within the models already on the shortlist/i);
    expect(STRATEGY_KIND_COPY.external).toMatch(/only choose among models the shortlist already allows/i);
  });
});

describe("runtime availability is READ from the gateway, never inferred from a name", () => {
  it("parses the effective entry and ignores values outside the two states", () => {
    const a = availabilityFrom([entry("pointsman.routing.strategy-availability",
      { priority: "registered", jev: "unregistered", lints: "maybe" })]);
    expect(a).toEqual({ priority: "registered", jev: "unregistered" });
    expect(availabilityFrom([])).toBeNull();
    expect(availabilityFrom([entry("pointsman.routing.strategy-availability", "registered")])).toBeNull();
  });

  it("distinguishes switched-off from typo from not-known-here", () => {
    const a = { priority: "registered" as const, jev: "unregistered" as const };
    expect(strategyStatus("jev", a)).toBe("unregistered");
    expect(strategyStatus("priority", a)).toBe("registered");
    expect(strategyStatus("lints", a)).toBe("availability-unknown");   // known name, gateway said nothing
    expect(strategyStatus("shiniest", a)).toBe("unknown-name");
    expect(strategyStatus("jev", null)).toBe("availability-unknown");
    expect(strategyStatus("shiniest", null)).toBe("unknown-name");
  });

  it("reads the task ranking only in its declared shape", () => {
    expect(taskModelsFrom([entry("pointsman.jev.task-models", { code: ["a", "b"], chat: "x", odd: [1] })]))
      .toEqual({ code: ["a", "b"] });
    expect(taskModelsFrom([])).toBeNull();
  });

  it("a hint is valid only inside the vocabulary, whatever the header's case", () => {
    expect(taskHint({ "X-Task-Type": "code" })).toBe("code");
    expect(taskHint({ "x-task-type": " CODE " })).toBe("code");
    expect(taskHint({ "X-Task-Type": "unknown" })).toBeNull();
    expect(taskHint({ "X-Task-Type": "poetry" })).toBeNull();
    expect(taskHint({})).toBeNull();
    expect(TASK_TYPES).not.toContain("unknown");
  });
});

describe("the rehearsal's options never lose a saved value", () => {
  it("offers the default-rule option first, every catalog name, and keeps an unknown current value labelled", () => {
    const plain = strategyOptions("jev").map((o) => o.value);
    expect(plain).toEqual(["", ...STRATEGY_NAMES]);
    const odd = strategyOptions("shiniest");
    expect(odd.map((o) => o.value)).toEqual(["", ...STRATEGY_NAMES, "shiniest"]);
    expect(odd.at(-1)!.label).toMatch(/not a rule Pointsman has/);
    expect(strategyOptions(null).map((o) => o.value)).toEqual(["", ...STRATEGY_NAMES]);
  });
});
