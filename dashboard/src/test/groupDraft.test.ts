import { describe, it, expect } from "vitest";
import { parse } from "yaml";
import { exportGroupDraft, groupDraftErrors, type GroupDraft } from "@/lib/groupDraft";
import type { Model } from "@/lib/registry";
const models = [{ id: "1", provider_name: "openai", model_id: "model-a", aliases: ["model-alias"], enabled: true }, { id: "2", provider_name: "anthropic", model_id: "model-b", enabled: false }] as Model[];
const draft = (patch: Partial<GroupDraft> = {}): GroupDraft => ({ name: "support-chat", strategy: "priority", description: "Support", when: "", downgradeTo: "", learnedWeights: false, sessionAffinity: false, candidates: [{ modelId: "1", weight: "1" }], ...patch });
describe("group export contract", () => {
  it("exports a typed, nested partial configuration with an explicit restart requirement", () => {
    const yaml = exportGroupDraft(draft(), models, []);
    expect(parse(yaml)).toEqual({ pointsman: { routing: { groups: { "support-chat": { strategy: "priority", description: "Support", "learned-weights": false, "session-affinity": false, candidates: [{ provider: "openai", model: "model-a", weight: 1 }] } } } } });
    expect(yaml).toContain("NOT APPLIED"); expect(yaml).toContain("restart");
  });
  it.each(["model-a", "model-alias", "existing", "bad.name", "__proto__", "", "a".repeat(65)])("refuses ambiguous or unsafe names: %s", name => expect(groupDraftErrors(draft({ name }), models, ["existing"]).length).toBeGreaterThan(0));
  it.each(["", "0", "-1", "1.5", "NaN", "2147483648"])("refuses invalid weights: %s", weight => expect(() => exportGroupDraft(draft({ candidates: [{ modelId: "1", weight }] }), models, [])).toThrow());
  it("refuses missing, disabled or duplicate candidates and unknown strategies/fallbacks", () => {
    for (const patch of [{ candidates: [] }, { candidates: [{ modelId: "2", weight: "1" }] }, { candidates: [{ modelId: "missing", weight: "1" }] }, { candidates: [{ modelId: "1", weight: "1" }, { modelId: "1", weight: "1" }] }, { strategy: "invented" }, { downgradeTo: "missing" }]) expect(() => exportGroupDraft(draft(patch), models, [])).toThrow();
  });
  it("keeps an advanced condition a quoted value rather than injected YAML", () => {
    const when = "#headers['X-Mode'] == 'batch'\n# still one value";
    expect(parse(exportGroupDraft(draft({ when }), models, [])).pointsman.routing.groups["support-chat"].when).toBe(when);
  });
  it("16 Oct 2026: exports objective only for a bandit group choosing lowest cost (balanced is the default)", () => {
    const g = (patch: Partial<GroupDraft>) => parse(exportGroupDraft(draft(patch), models, [])).pointsman.routing.groups["support-chat"];
    expect(g({ strategy: "bandit", objective: "cost" }).objective).toBe("cost");
    expect(g({ strategy: "bandit", objective: "balanced" })).not.toHaveProperty("objective");
    expect(g({ strategy: "priority", objective: "cost" })).not.toHaveProperty("objective");   // the server would refuse it
  });
});
