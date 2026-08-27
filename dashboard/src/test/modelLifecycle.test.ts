/**
 * The client-side REQ-REG lifecycle rules (the UI never eats a raw 400) +
 * the cost preview - all pure, tested
 * directly. (The regex tester is gone with its form control: resolution never
 * reads per-model patterns.)
 *
 * Mutations:
 *  · delete the DEPRECATED→retirement_date check → the "blocked" test reddens;
 *  · delete the RETIRED→successor/ack check → its test reddens;
 *  · make draftToRequest omit lifecycle → the "sends the lifecycle" test reddens;
 */
import { describe, expect, it } from "vitest";
import {
  validateLifecycle, draftToRequest, emptyModelDraft, fromModel, dailyCostEstimate,
  type ModelDraft,
} from "@/pages/connect/modelLifecycle";

const base = (over: Partial<ModelDraft> = {}): ModelDraft => ({ ...emptyModelDraft("openai"), ...over });

describe("validateLifecycle", () => {
  it("ACTIVE with nothing else is fine", () => {
    expect(validateLifecycle(base({ lifecycle: "ACTIVE" }), false).ok).toBe(true);
  });

  it("DEPRECATED without a retirement_date is BLOCKED client-side (REQ-REG-04)", () => {
    const v = validateLifecycle(base({ lifecycle: "DEPRECATED", retirement_date: "" }), false);
    expect(v.ok).toBe(false);
    expect(v.errors.retirement_date).toBeTruthy();
  });

  it("DEPRECATED with a retirement_date passes", () => {
    expect(validateLifecycle(base({ lifecycle: "DEPRECATED", retirement_date: "2027-01-01" }), false).ok).toBe(true);
  });

  it("RETIRED without successor or ack is BLOCKED", () => {
    const v = validateLifecycle(base({ lifecycle: "RETIRED", successor_model: "", no_successor_ack: false }), false);
    expect(v.ok).toBe(false);
    expect(v.errors.successor_model).toBeTruthy();
  });

  it("RETIRED with a successor passes; RETIRED with the ack passes", () => {
    expect(validateLifecycle(base({ lifecycle: "RETIRED", successor_model: "gpt-5" }), false).ok).toBe(true);
    expect(validateLifecycle(base({ lifecycle: "RETIRED", no_successor_ack: true }), false).ok).toBe(true);
  });

  it("editing a non-ACTIVE row and setting ACTIVE is blocked (REQ-REG-03 monotonicity)", () => {
    const v = validateLifecycle(base({ lifecycle: "ACTIVE" }), /* editingNonActive */ true);
    expect(v.ok).toBe(false);
    expect(v.errors.lifecycle).toBeTruthy();
  });
});

describe("draftToRequest", () => {
  it("ALWAYS sends the lifecycle (never omits it — REQ-REG-03)", () => {
    const req = draftToRequest(base({ lifecycle: "DEPRECATED", retirement_date: "2027-01-01" }));
    expect(req.lifecycle).toBe("DEPRECATED");
    expect("lifecycle" in req).toBe(true);
  });

  it("parses lists and numbers into the snake_case wire shape", () => {
    const req = draftToRequest(base({
      model_id: "gpt-4o", aliases: "gpt4o, gpt-4", input_per1k: "0.0025",
      tags: "chat reasoning",
    }));
    expect(req.aliases).toEqual(["gpt4o", "gpt-4"]);
    expect(req.tags).toEqual(["chat", "reasoning"]);
    expect(req.input_per1k).toBe(0.0025);
  });

  // routing_patterns is RETIRED server-side (the door refuses writes that set it), so the
  // draft no longer carries it at all - a request that never mentions the field cannot be
  // refused, and there is no column left to wipe.
  it("the retired routing_patterns field is never sent", () => {
    expect("routing_patterns" in (draftToRequest(base({})) as object)).toBe(false);
  });
});

describe("dailyCostEstimate", () => {
  it("computes ~$/day at 1k req (500 in / 500 out)", () => {
    // 1000 req * (0.002*0.5 + 0.006*0.5) = 1000 * 0.004 = 4
    expect(dailyCostEstimate(0.002, 0.006)).toBeCloseTo(4, 5);
    expect(dailyCostEstimate(null, null)).toBe(0);
  });
});
