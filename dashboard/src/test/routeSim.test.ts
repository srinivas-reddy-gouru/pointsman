import { describe, expect, it } from "vitest";
import type { ConfigEntry } from "@/lib/control";
import { probeableHeaders, parseGroups, simulate } from "@/pages/control/routeSim";
import { STRATEGY_NAMES, TASK_TYPES } from "@/pages/control/strategyCatalog";

/**
 * The routing walkthrough's engine.
 *
 * <p><b>These fixtures ask for the GROUP BY NAME</b>, because that is how the gateway resolves one:
 * {@code CandidateResolver} is {@code groups().get(requestedModel)}. An earlier version of these
 * tests asked for a member model and expected the group to intercept it, which is not a thing the
 * gateway does - the tests agreed with a wrong implementation and so could not catch it.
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
    const stage2 = simulate(entries, req("odd")).steps.find((s) => s.stage === 2)!;
    expect(stage2.status).toBe("unknown");
    expect(stage2.because).toMatch(/is not one this page can check/i);
    expect(stage2.because).toMatch(/falls back to the plain routing rules/i);
  });

  it("names the rule but refuses to pick a winner for measurement-driven strategies", () => {
    for (const s of ["latency-based", "least-busy", "rate-limit-aware", "cost-based"]) {
      const result = simulate([...BASE, group("g", { strategy: s })], req("g"));
      const stage3 = result.steps.find((st) => st.stage === 3)!;
      expect(stage3.status, s).toBe("unknown");
      expect(stage3.because, s).toMatch(/only exists inside the running gateway/i);
    }
  });

  it("flags a strategy name that does not exist, and says traffic still flows", () => {
    const result = simulate([...BASE, group("g", { strategy: "shiniest" })], req("g"));
    const stage3 = result.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("warn");
    expect(stage3.because).toMatch(/falls back to the default rule rather than failing/i);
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

describe("a group is a NAME YOU ASK FOR, not an interceptor", () => {
  // The bug this describe block exists for: asking for claude-haiku-4-5 used to be answered with
  // "the chat-balanced group takes it, shortlist: gpt-4o-mini, claude-haiku-4-5" - telling a reader
  // their request for one model might be served by another. CandidateResolver never does that.
  it("does not let a group intercept a request that named a plain model", () => {
    const entries = [...BASE, group("chat", { when: null })];
    const result = simulate(entries, req("gpt-4o-mini"));   // a MEMBER of the group, by name
    expect(result.path.askedForGroup).toBe(false);
    const stage2 = result.steps.find((s) => s.stage === 2)!;
    expect(stage2.outcome).toMatch(/Just the one: "gpt-4o-mini" itself/);
    expect(stage2.because).toMatch(/Groups are not consulted here/i);
    expect(stage2.because).toMatch(/Nothing can quietly substitute a different model/i);
  });

  it("offers the groups as an alternative, so the reader learns what asking for one would do", () => {
    const entries = [...BASE, group("chat", { when: null })];
    const stage2 = simulate(entries, req("gpt-4o-mini")).steps.find((s) => s.stage === 2)!;
    expect(stage2.detail?.[0].label).toBe("chat");
    expect(stage2.detail?.[0].note).toMatch(/ask for "chat" instead and you get a choice of 2/);
  });

  it("resolves the group when the group's own name is asked for", () => {
    const entries = [...BASE, group("chat", { when: null })];
    const result = simulate(entries, req("chat"));
    expect(result.path.askedForGroup).toBe(true);
    expect(result.steps[0].outcome).toMatch(/is a GROUP, not a single model/);
    expect(result.steps.find((s) => s.stage === 2)!.outcome).toMatch(/shortlist is 2 models/i);
  });

  it("falls back to the plain rules when the group's condition misses - it does not fail", () => {
    const entries = [...BASE, group("hot", { when: "#headers['X-Priority'] == 'high'" })];
    const miss = simulate(entries, req("hot"));
    expect(miss.path.conditionFits).toBe(false);
    expect(text(entries, req("hot"))).toMatch(/carries no X-Priority header/);
    expect(miss.steps.find((s) => s.stage === 2)!.outcome)
      .toMatch(/falls back to the plain routing rules/i);

    const hit = simulate(entries, req("hot", { "X-Priority": "high" }));
    expect(hit.path.conditionFits).toBe(true);
    expect(text(entries, req("hot", { "X-Priority": "high" })))
      .toMatch(/the request carries X-Priority: high/);
  });

  it("explains the no-groups case as a real outcome, not an empty list", () => {
    const stage2 = simulate(BASE, req("gpt-4o")).steps.find((s) => s.stage === 2)!;
    expect(stage2.outcome).toMatch(/Just the one/i);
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
    const stage3 = simulate([...BASE, group("g")], req("g")).steps.find((s) => s.stage === 3)!;
    expect(stage3.detail?.map((d) => d.note)).toEqual(["about 70% of the time", "about 30% of the time"]);
  });

  it("says there is nothing to pick when a group has one candidate", () => {
    const one = group("g", { candidates: [{ provider: "openai", model: "gpt-4o-mini", weight: 1 }] });
    const stage3 = simulate([...BASE, one], req("g")).steps.find((s) => s.stage === 3)!;
    expect(stage3.outcome).toMatch(/nothing to pick/i);
  });

  it("describes the learning strategies as trying others on purpose, not as picking the best", () => {
    // The measurement/judgement rule the belief screens follow: the router has a favourite, it
    // does not have a verdict.
    const stage3 = simulate([...BASE, group("g", { strategy: "bandit" })], req("g"))
      .steps.find((s) => s.stage === 3)!;
    expect(stage3.because).toMatch(/tries another on purpose/i);
    expect(stage3.outcome).not.toMatch(/\bbest model\b/i);
  });
});

describe("stage 4: the recovery sentence reflects the settings", () => {
  it("reports the attempt cap and whether trading up is allowed", () => {
    const off = simulate([...BASE, group("g")], req("g")).steps.find((s) => s.stage === 4)!;
    expect(off.outcome).toMatch(/up to 3 times/);
    expect(off.because).toMatch(/will not reach for a pricier model/i);

    const entries = [...BASE.filter((e) => e.key !== "pointsman.fallback.allow-tier-up"),
      entry("pointsman.fallback.allow-tier-up", true), group("g")];
    const on = simulate(entries, req("g")).steps.find((s) => s.stage === 4)!;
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

describe("external classification (jev): honest and offline", () => {
  // What the gateway reports as WIRED; the page never infers this from a name.
  const availability = (jev: "registered" | "unregistered") =>
    entry("pointsman.routing.strategy-availability", { priority: "registered", jev, lints: "unregistered" });
  const rankings = entry("pointsman.jev.task-models", { code: ["claude-haiku-4-5", "gpt-4o-mini"] });

  it("names the rule, makes no call and invents no winner", () => {
    const result = simulate([...BASE, group("g", { strategy: "jev" })], req("g"));
    const stage3 = result.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("unknown");
    expect(stage3.because).toMatch(/makes no such call and does not guess the label/i);
    expect(result.resolution.deterministicPick).toBeNull();
    expect(stage3.detail?.some((d) => d.picked)).toBeFalsy();
  });

  const jevEntries = [...BASE, availability("registered"), rankings, group("g", { strategy: "jev" })];
  const hinted = (tenantEligibility?: "allowed" | "denied" | "unknown") =>
    ({ model: "g", headers: { "X-Task-Type": "code" }, tenantEligibility });

  it("a valid hint with UNKNOWN tenant eligibility is a conditional preview - never a winner (review F4)", () => {
    // The real strategy checks the allowlist BEFORE the hint; this page cannot see the tenant.
    for (const r of [simulate(jevEntries, hinted()), simulate(jevEntries, hinted("unknown"))]) {
      const stage3 = r.steps.find((s) => s.stage === 3)!;
      expect(r.resolution.deterministicPick).toBeNull();
      expect(stage3.status).toBe("unknown");
      expect(stage3.outcome).toMatch(/If this tenant has opted in.*claude-haiku-4-5.*if not, the first model takes it.*gpt-4o-mini/i);
      expect(stage3.detail?.some((d) => d.picked)).toBeFalsy();
      expect(stage3.detail?.find((d) => d.label.includes("claude"))?.note).toBe("if the tenant opted in");
      expect(stage3.detail?.find((d) => d.label.includes("gpt-4o-mini"))?.note).toBe("if the tenant has not opted in");
    }
  });

  it("with the tenant known to be ALLOWED, the hint applies the ranking inside the shortlist, still without a call", () => {
    const r = simulate(jevEntries, hinted("allowed"));
    expect(r.resolution.deterministicPick).toBe("anthropic / claude-haiku-4-5");
    const stage3 = r.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("ok");
    expect(stage3.because).toMatch(/cannot add a model the shortlist does not already allow/i);
    expect(stage3.detail?.find((d) => d.picked)?.label).toBe("anthropic / claude-haiku-4-5");
  });

  it("with the tenant known to be DENIED, the hint is not applied and the first model takes it", () => {
    const r = simulate(jevEntries, hinted("denied"));
    expect(r.resolution.deterministicPick).toBe("openai / gpt-4o-mini");
    const stage3 = r.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("ok");
    expect(stage3.outcome).toMatch(/has not opted in.*first model takes it: openai \/ gpt-4o-mini/i);
    expect(stage3.because).toMatch(/checks the tenant's opt-in before it reads any hint/i);
  });

  it("a DENIED tenant without any hint gets the first model and no classification or export is described", () => {
    const r = simulate(jevEntries, { model: "g", headers: {}, tenantEligibility: "denied" });
    expect(r.resolution.deterministicPick).toBe("openai / gpt-4o-mini");
    const stage3 = r.steps.find((s) => s.stage === 3)!;
    expect(stage3.status).toBe("ok");
    expect(stage3.outcome).toMatch(/nothing is classified or exported and the first model takes it/i);
    expect(stage3.outcome).not.toMatch(/classifier's task label maps/i);
    expect(stage3.because).toMatch(/no conversation leaves the gateway/i);
  });

  it("a hint whose ranking names nothing on the shortlist falls to the first model - never to a model outside it", () => {
    const elsewhere = entry("pointsman.jev.task-models", { code: ["not-on-this-shortlist"] });
    const entries = [...BASE, availability("registered"), elsewhere, group("g", { strategy: "jev" })];
    const allowed = simulate(entries, { model: "g", headers: { "x-task-type": "CODE" }, tenantEligibility: "allowed" });
    expect(allowed.resolution.deterministicPick).toBe("openai / gpt-4o-mini");
    expect(allowed.steps.find((s) => s.stage === 3)!.outcome).toMatch(/names nothing on this shortlist/i);
    const unknown = simulate(entries, { model: "g", headers: { "x-task-type": "CODE" } });
    expect(unknown.resolution.deterministicPick).toBeNull();
    expect(unknown.steps.find((s) => s.stage === 3)!.outcome).toMatch(/Either way the first model takes it/i);
  });

  it("a hint outside the vocabulary, or a task with no ranking, is not applied", () => {
    for (const headers of [{ "X-Task-Type": "poetry" }, { "X-Task-Type": "chat" }]) {
      const r = simulate([...BASE, availability("registered"), rankings, group("g", { strategy: "jev" })], req("g", headers));
      expect(r.resolution.deterministicPick, JSON.stringify(headers)).toBeNull();
      expect(r.steps.find((s) => s.stage === 3)!.status).toBe("unknown");
    }
  });

  it("a known rule that is switched off says so, names the rule that decides, and is not called a typo", () => {
    for (const s of ["jev", "lints"]) {
      const result = simulate([...BASE, availability("unregistered"), group("g", { strategy: s })], req("g"));
      const stage3 = result.steps.find((x) => x.stage === 3)!;
      expect(stage3.status, s).toBe("warn");
      expect(stage3.outcome, s).toMatch(/knows but has switched off/i);
      expect(stage3.outcome, s).toMatch(/"weighted-random" decides/);
      expect(stage3.because, s).not.toMatch(/not a rule Pointsman has/);
      expect(result.resolution.strategy, s).toBe("weighted-random");
    }
  });

  it("without an availability entry (an older gateway) a known rule is still described as itself", () => {
    const stage3 = simulate([...BASE, group("g", { strategy: "lints" })], req("g")).steps.find((x) => x.stage === 3)!;
    expect(stage3.status).toBe("unknown");
    expect(stage3.because).toMatch(/learns from how past answers turned out/i);
  });

  it("a group configured with a yaml alias is explained as the rule it resolves to, not as a typo (S3)", () => {
    for (const [alias, bean] of [["cost", "cost-based"], ["latency", "latency-based"], ["usage", "rate-limit-aware"]]) {
      const stage3 = simulate([...BASE, group("g", { strategy: alias })], req("g")).steps.find((x) => x.stage === 3)!;
      expect(stage3.status, alias).toBe("unknown");                          // measured: no invented winner
      expect(stage3.because, alias).toMatch(new RegExp(`"${bean}" rule reads a live measurement`));
      expect(stage3.outcome, alias).not.toMatch(/not a rule Pointsman has/);
    }
  });

  it("every catalog name is a rule the walkthrough explains; only a name outside it takes the typo path", () => {
    for (const s of STRATEGY_NAMES) {
      const stage3 = simulate([...BASE, group("g", { strategy: s })], req("g")).steps.find((x) => x.stage === 3)!;
      expect(stage3.outcome, s).not.toMatch(/not a rule Pointsman has/);
    }
    expect(TASK_TYPES.length).toBeGreaterThan(0);
  });
});

describe("quality-guarded: never described as degrading", () => {
  it("switched off, the walkthrough stops (the gateway refuses to start), never 'the default rule decides'", () => {
    const cfg = [...BASE, group("g", { strategy: "quality-guarded" }),
      entry("pointsman.routing.strategy-availability", { "quality-guarded": "unregistered" })];
    const r = simulate(cfg, req("g"));
    const stage3 = r.steps.find((x) => x.stage === 3)!;
    expect(stage3.status).toBe("stop");
    expect(stage3.outcome).not.toMatch(/default rule/);
    expect(r.steps.find((x) => x.stage === 4)).toBeUndefined();
  });

  it("switched on, it says the pick depends on evidence this page does not have", () => {
    const stage3 = simulate([...BASE, group("g", { strategy: "quality-guarded" })], req("g")).steps.find((x) => x.stage === 3)!;
    expect(stage3.status).toBe("unknown");
    expect(stage3.because).toMatch(/503 quality_policy_unavailable/);
  });
});
