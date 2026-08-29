import { describe, expect, it } from "vitest";
import type { ConfigEntry } from "@/lib/control";
import { probeableHeaders, parseGroups, simulate } from "@/pages/control/routeSim";

/**
 * The routing walkthrough's engine.
 *
 * <p>What is pinned here is mostly what it REFUSES to say. A walkthrough that guesses is worse than
 * no walkthrough: a newcomer has no way to tell a confident wrong answer from a right one, and this
 * one is aimed squarely at newcomers. So the tests below care less about the happy path than about
 * the three places it must decline - a condition it cannot evaluate, a strategy whose pick depends
 * on live numbers, and a strategy name that does not exist.
 */

const entry = (key: string, value: unknown, mutability = "boot"): ConfigEntry =>
  ({ key, value, source: "yaml", mutability, description: "" } as ConfigEntry);

const group = (name: string, over: Record<string, unknown> = {}) =>
  entry(`pointsman.routing.groups.${name}`, {
    strategy: "weighted-random", downgrade_to: null, when: null, description: null,
    learned_weights: false,
    candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 7 },
                 { provider: "anthropic", model: "claude-haiku-4-5", weight: 3 }],
    ...over,
  });

const BASE: ConfigEntry[] = [
  entry("pointsman.routing.default-strategy", "weighted-random", "refreshable"),
  entry("pointsman.resolution.unknown-model", "reject"),
  entry("pointsman.routing.smart-routing-enabled", false),
  entry("pointsman.fallback.max-attempts", 3),
  entry("pointsman.fallback.allow-tier-up", false),
];

const req = (model: string, headers: Record<string, string> = {}) => ({ model, headers });
const text = (entries: ConfigEntry[], r: ReturnType<typeof req>) =>
  simulate(entries, r).steps
    .map((s) => [s.outcome, s.because, ...(s.detail ?? []).map((d) => d.note)].join(" "))
    .join(" | ");

describe("it declines rather than guesses", () => {
  it("says a condition it cannot evaluate is uncheckable, instead of assuming either way", () => {
    // Real conditions are SpEL evaluated server-side against the request. Only the equality form
    // can be checked here; anything else has to be admitted, not silently treated as false.
    const entries = [...BASE, group("odd", { when: "#tokens > 4000 and #tenant.startsWith('acme')" })];
    const result = simulate(entries, req("gpt-4o-mini"));
    const stage2 = result.steps.find((s) => s.stage === 2)!;
    expect(stage2.status).toBe("warn");
    expect(stage2.detail?.[0].note).toMatch(/cannot be checked here/i);
    expect(stage2.detail?.[0].note).toMatch(/the engine evaluates it against the real request/i);
  });

  it("names the rule but refuses to pick a winner for measurement-driven strategies", () => {
    for (const s of ["latency-based", "least-busy", "rate-limit-aware", "cost-based"]) {
      const result = simulate([...BASE, group("g", { strategy: s })], req("gpt-4o-mini"));
      const stage3 = result.steps.find((st) => st.stage === 3)!;
      expect(stage3.status, s).toBe("unknown");
      expect(stage3.because, s).toMatch(/only exists inside the running gateway/i);
    }
  });

  it("flags a strategy name that does not exist, and says traffic still flows", () => {
    const result = simulate([...BASE, group("g", { strategy: "shiniest" })], req("gpt-4o-mini"));
    const stage3 = result.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("warn");
    expect(stage3.because).toMatch(/falls back to the default strategy rather than failing/i);
  });
});

describe("stage 1: what was asked for", () => {
  it("stops on an unknown model when the rule is reject, and names the rule", () => {
    const result = simulate([...BASE, group("g")], req("nonesuch"));
    expect(result.settled).toBe(false);
    expect(result.steps).toHaveLength(1);
    expect(result.steps[0].status).toBe("stop");
    expect(result.steps[0].because).toMatch(/unknown-model setting, which is "reject"/);
  });

  it("keeps going on an unknown model when the rule is not reject", () => {
    const entries = [...BASE.filter((e) => e.key !== "pointsman.resolution.unknown-model"),
      entry("pointsman.resolution.unknown-model", "default-model"), group("g")];
    const result = simulate(entries, req("nonesuch"));
    expect(result.steps[0].status).toBe("warn");
    expect(result.steps.length).toBeGreaterThan(1);
  });

  it("stops on a nameless request when smart routing is off, and explains why", () => {
    const result = simulate([...BASE, group("g")], req(""));
    expect(result.steps[0].status).toBe("stop");
    expect(result.steps[0].because).toMatch(/nothing to route and nothing to guess with/i);
  });

  it("routes a nameless request by tier when smart routing is on", () => {
    const entries = [...BASE.filter((e) => e.key !== "pointsman.routing.smart-routing-enabled"),
      entry("pointsman.routing.smart-routing-enabled", true), group("g")];
    expect(simulate(entries, req("")).steps[0].status).toBe("ok");
  });
});

describe("stage 2: which group takes it", () => {
  it("matches an equality condition against the pretend headers, both ways", () => {
    const entries = [...BASE, group("hot", { when: "#headers['X-Priority'] == 'high'" })];
    expect(text(entries, req("gpt-4o-mini"))).toMatch(/carries no X-Priority header/);
    expect(text(entries, req("gpt-4o-mini", { "X-Priority": "high" })))
      .toMatch(/the request carries X-Priority: high/);
  });

  it("gives the request to the FIRST match and says the later one was too late", () => {
    // Order matters in the engine, so it has to matter visibly here - otherwise a reader with two
    // overlapping groups cannot work out which of them is actually running.
    const entries = [...BASE, group("first"), group("second")];
    const stage2 = simulate(entries, req("gpt-4o-mini")).steps.find((s) => s.stage === 2)!;
    expect(stage2.detail?.find((d) => d.label === "first")?.picked).toBe(true);
    expect(stage2.detail?.find((d) => d.label === "second")?.note)
      .toMatch(/an earlier group already took this request/i);
  });

  it("explains the no-groups case as a real outcome, not an empty list", () => {
    const stage2 = simulate(BASE, req("gpt-4o")).steps.find((s) => s.stage === 2)!;
    expect(stage2.outcome).toMatch(/only ever one option/i);
  });

  it("does NOT claim a name is unknown when it has no list to check against", () => {
    // Caught by the no-groups test above: with no groups, the only model names this page can see
    // is the empty set, so every name looked unregistered and the walkthrough reported "reject"
    // for models that route fine. It has to admit the limit instead of inventing a verdict.
    const step1 = simulate(BASE, req("gpt-4o")).steps[0];
    expect(step1.status).toBe("unknown");
    expect(step1.because).toMatch(/not something this page can check/i);
    expect(simulate(BASE, req("gpt-4o")).settled).toBe(true);
  });
});

describe("stage 3: how the pick is explained", () => {
  it("turns weights into how often each one wins", () => {
    const stage3 = simulate([...BASE, group("g")], req("gpt-4o-mini")).steps.find((s) => s.stage === 3)!;
    expect(stage3.detail?.map((d) => d.note)).toEqual(["about 70% of the time", "about 30% of the time"]);
  });

  it("says there is nothing to pick when a group has one candidate", () => {
    const one = group("g", { candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 }] });
    const stage3 = simulate([...BASE, one], req("gpt-4o-mini")).steps.find((s) => s.stage === 3)!;
    expect(stage3.outcome).toMatch(/nothing to pick/i);
  });

  it("describes the learning strategies as trying others on purpose, not as picking the best", () => {
    // The measurement/judgement rule the belief screens follow: the router has a favourite, it
    // does not have a verdict.
    const stage3 = simulate([...BASE, group("g", { strategy: "bandit" })], req("gpt-4o-mini"))
      .steps.find((s) => s.stage === 3)!;
    expect(stage3.because).toMatch(/tries another on purpose/i);
    expect(stage3.outcome).not.toMatch(/\bbest model\b/i);
  });
});

describe("stage 4: the recovery sentence reflects the settings", () => {
  it("reports the attempt cap and whether trading up is allowed", () => {
    const off = simulate([...BASE, group("g")], req("gpt-4o-mini")).steps.find((s) => s.stage === 4)!;
    expect(off.outcome).toMatch(/up to 3 times/);
    expect(off.because).toMatch(/will not reach for a pricier model/i);

    const entries = [...BASE.filter((e) => e.key !== "pointsman.fallback.allow-tier-up"),
      entry("pointsman.fallback.allow-tier-up", true), group("g")];
    const on = simulate(entries, req("gpt-4o-mini")).steps.find((s) => s.stage === 4)!;
    expect(on.because).toMatch(/allowed to reach for a pricier model/i);
  });
});

describe("the header toggles are derived from the configuration, not hardcoded", () => {
  it("offers exactly the headers the configured conditions test", () => {
    const entries = [group("a", { when: "#headers['X-Priority'] == 'high'" }),
                     group("b", { when: "#headers['X-Batch'] == 'true'" }),
                     group("c", { when: "#tokens > 100" }),
                     group("d", { when: "#headers['X-Priority'] == 'high'" })];
    expect(probeableHeaders(parseGroups(entries)))
      .toEqual([{ header: "X-Priority", equals: "high" }, { header: "X-Batch", equals: "true" }]);
  });
});
