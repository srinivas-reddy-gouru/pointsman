import { describe, expect, it } from "vitest";
import {
  assembleVerdicts, declaresFeature, firstRunSteps, firstRunVisible,
  type ProbeInputs,
} from "@/pages/control/canvasStages";
import type { Model, Provider } from "@/lib/registry";
import type { BeliefState } from "@/lib/bandit";
import type { DryRunResponse, EffectiveConfig } from "@/lib/control";
import type { SimResult } from "@/pages/control/routeSim";

/**
 * The canvas's verdict engine - the honesty contract, pinned.
 *
 * <p>The load-bearing tests are the UNKNOWNS. A probe surface earns trust by refusing to guess:
 * identity and the allow set are resolved per request server-side, so their verdicts must say
 * "cannot be checked here" in every state - a green tick on either would be the pretty lie this
 * whole page exists to not tell. Mutation to watch for: someone "improving" the identity stage to
 * show ok because the org list loaded.
 */

const base = (over: Partial<ProbeInputs> = {}): ProbeInputs => ({
  probe: { model: "chat-balanced", taskType: "", message: "hello", wantsTools: false, headers: {} },
  sim: null, dryRun: null, dryRunFailed: false,
  config: null, providers: null, models: null, belief: null,
  ...over,
});

const model = (model_id: string, features: string[] | null): Model =>
  ({ id: `m-${model_id}`, model_id, capabilities: features ? { features } : null } as unknown as Model);
const provider = (name: string, enabled: boolean, credential_resolves: boolean): Provider =>
  ({ id: `p-${name}`, name, enabled, credential_resolves } as Provider);
const belief = (over: Partial<BeliefState>): BeliefState =>
  ({ enabled: true, fetched: true, version: 412, fetched_at: null, age_seconds: 1,
     poll_interval_ms: 10_000, workloads: [], lints_key_count: 0, ...over });

describe("the stages that refuse to guess", () => {
  it("identity and allow set say 'cannot be checked here' whatever has loaded", () => {
    // Even with every query resolved, these truths live server-side, per request.
    const v = assembleVerdicts(base({
      providers: [provider("openai", true, true)],
      models: [model("gpt-4o", null)],
      belief: belief({}),
    }));
    for (const stage of ["identity", "allow"] as const) {
      expect(v[stage].status).toBe("unknown");
      expect(v[stage].text).toBe("cannot be checked here");
    }
  });

  it("cache never claims hit or miss - config cannot know what is stored", () => {
    const config = {
      routing: [], guardrails: [], budgets: [],
      cache: [{ key: "pointsman.cache.modalities.text.threshold", value: 0.92,
        source: "yaml", mutability: "live", description: "" }],
    } as EffectiveConfig;
    const v = assembleVerdicts(base({ config }));
    expect(v.cache.status).toBe("unknown");
    expect(v.cache.text).toBe("would check at 0.92");   // what config DOES decide is stated
  });
});

describe("capability", () => {
  it("excludes nothing when the probe asks for no tools", () => {
    const v = assembleVerdicts(base({ models: [model("a", null)] }));
    expect(v.capability.status).toBe("ok");
    expect(v.capability.text).toBe("nothing to exclude");
  });

  it("refuses with no_capable_model_allowed when tools are asked and nothing declares them", () => {
    // The real gateway's behavior: a fresh registry declares nothing, so tools requests refuse.
    const v = assembleVerdicts(base({
      probe: { model: "", taskType: "", message: "", wantsTools: true, headers: {} },
      models: [model("gpt-4o", null), model("haiku", ["vision"])],
    }));
    expect(v.capability.status).toBe("stop");
    expect(v.capability.because).toContain("no_capable_model_allowed");
  });

  it("counts and names the qualifying models when some declare tools", () => {
    const v = assembleVerdicts(base({
      probe: { model: "", taskType: "", message: "", wantsTools: true, headers: {} },
      models: [model("gpt-4o", ["tools"]), model("haiku", null), model("sonnet", ["TOOLS"])],
    }));
    expect(v.capability.text).toBe("2 of 3 models qualify");
    expect(v.capability.because).toContain("gpt-4o");
  });

  it("matches feature casing both ways - rows write lowercase, the catalog wire is uppercase", () => {
    expect(declaresFeature(model("a", ["tools"]), "TOOLS")).toBe(true);
    expect(declaresFeature(model("a", ["TOOLS"]), "tools")).toBe(true);
    expect(declaresFeature(model("a", null), "tools")).toBe(false);
  });
});

describe("guardrails - the one stage answered by the server", () => {
  const rows = (verdicts: [string, string, string][]): DryRunResponse => ({
    rows: verdicts.map(([name, effective_state, verdict], i) => ({
      name, stage: "input", order: i + 1, effective_state: effective_state as "enforce",
      saw: "original", verdict,
    })),
    transforms: [],
  });

  it("says 'not traced yet' before a trace, never a fabricated pass", () => {
    expect(assembleVerdicts(base({})).guardrails.status).toBe("unknown");
  });

  it("says the dry run is unavailable when it failed - and that nothing is simulated client-side", () => {
    const v = assembleVerdicts(base({ dryRunFailed: true }));
    expect(v.guardrails.status).toBe("unknown");
    expect(v.guardrails.because).toContain("never");
  });

  it("names the blocking rule, from the server's own closed vocabulary", () => {
    const v = assembleVerdicts(base({
      dryRun: rows([["max-length", "enforce", "would pass"], ["no-keys", "enforce", "would block"]]),
    }));
    expect(v.guardrails.status).toBe("stop");
    expect(v.guardrails.text).toBe("no-keys would block");
  });

  it("counts flags and redactions without calling them blocks", () => {
    const v = assembleVerdicts(base({
      dryRun: rows([
        ["max-length", "enforce", "would pass"],
        ["pii", "monitor", "would flag"],
        ["redactor", "enforce", "would redact: 2"],
      ]),
    }));
    expect(v.guardrails.status).toBe("ok");
    expect(v.guardrails.because).toContain("1 would redact");
    expect(v.guardrails.because).toContain("1 would flag");
  });

  it("excludes 'not reached' rows from the evaluated count", () => {
    const v = assembleVerdicts(base({
      dryRun: rows([["a", "enforce", "would pass"], ["b", "enforce", "not reached"]]),
    }));
    expect(v.guardrails.text).toMatch(/^1 rule pass/);
  });
});

describe("route - routeSim's verdict, restated not reinterpreted", () => {
  const sim = (over: Partial<SimResult>): SimResult => ({
    steps: [{ stage: 1, title: "t", outcome: "The outcome.", because: "Because.", status: "ok" }],
    settled: true,
    path: { askedForGroup: false, conditionFits: null, choiceMade: false, rejected: false, reached: 1 },
    resolution: { shortlist: [], strategy: null, deterministicPick: null },
    ...over,
  });

  it("is unknown before a trace", () => {
    expect(assembleVerdicts(base({})).route.status).toBe("unknown");
  });

  it("a rejected walkthrough reads stop", () => {
    const v = assembleVerdicts(base({
      sim: sim({ settled: false, path: { askedForGroup: false, conditionFits: null, choiceMade: false, rejected: true, reached: 1 } }),
    }));
    expect(v.route.status).toBe("stop");
    expect(v.route.text).toBe("would be refused");
  });

  it("an unsettled walkthrough reads warn - it cannot name a winner and says so", () => {
    // A measured strategy decides from live numbers a config trace does not have. The chip must
    // not pretend otherwise.
    const v = assembleVerdicts(base({ sim: sim({ settled: false }) }));
    expect(v.route.status).toBe("warn");
    expect(v.route.text).toBe("cannot name a single winner");
  });

  it("a settled walkthrough carries the sim's own last outcome", () => {
    const v = assembleVerdicts(base({ sim: sim({}) }));
    expect(v.route.status).toBe("ok");
    expect(v.route.text).toBe("The outcome.");
  });
});

describe("provider and learn", () => {
  it("no enabled provider is a stop - nothing can serve anything", () => {
    const v = assembleVerdicts(base({ providers: [provider("openai", false, true)] }));
    expect(v.provider.status).toBe("stop");
  });

  it("an enabled provider with an unresolvable credential is named, as a warning", () => {
    const v = assembleVerdicts(base({
      providers: [provider("openai", true, true), provider("azure", true, false)],
    }));
    expect(v.provider.status).toBe("warn");
    expect(v.provider.text).toBe("azure: credential missing");
  });

  it("bandit off reads as a configuration state, not a failure", () => {
    const v = assembleVerdicts(base({ belief: belief({ enabled: false }) }));
    expect(v.learn.status).toBe("unknown");
    expect(v.learn.because).toContain("not a failure");
  });

  it("enabled-but-never-fetched warns about uniform priors", () => {
    const v = assembleVerdicts(base({ belief: belief({ fetched: false, version: null }) }));
    expect(v.learn.status).toBe("warn");
  });

  it("live learning names its version", () => {
    expect(assembleVerdicts(base({ belief: belief({}) })).learn.text).toBe("learning live - v412");
  });
});

describe("first run", () => {
  it("checks what it can verify and only that", () => {
    const steps = firstRunSteps([provider("openai", true, true)], [], 0);
    expect(steps[0].done).toBe(true);    // provider exists
    expect(steps[1].done).toBe(false);   // no models
    expect(steps[2].done).toBe(false);   // zero keys, verifiably
  });

  it("an unknowable keys count is null, never claimed either way", () => {
    expect(firstRunSteps([], [], null)[2].done).toBeNull();
  });

  it("the last step is never claimed done - nothing here can verify a sent request", () => {
    // A checkbox that cannot be verified is a lying control; this one renders as a link.
    const steps = firstRunSteps([provider("p", true, true)], [model("m", null)], 5);
    expect(steps[3].done).toBeNull();
  });

  it("the strip shows only while a verifiable step is missing", () => {
    expect(firstRunVisible(firstRunSteps([], [], null))).toBe(true);
    expect(firstRunVisible(firstRunSteps([provider("p", true, true)], [model("m", null)], 3))).toBe(false);
    // all-null (nothing verifiable either way) hides rather than nags
    expect(firstRunVisible(firstRunSteps(null, null, null))).toBe(false);
  });
});
