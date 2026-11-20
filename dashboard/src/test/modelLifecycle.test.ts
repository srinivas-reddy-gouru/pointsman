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
  validateLifecycle, draftToRequest, emptyModelDraft, dailyCostEstimate, fromModel,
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
  it("ALWAYS sends the lifecycle (never omits it - REQ-REG-03)", () => {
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

/**
 * 947a5af opened the cache-rate admin door (cache_read_per1k / cache_write_per1k on the model
 * request and response) after the dashboard's last commit, so the form had no way to write them
 * and direct SQL stayed the only route in. These pin the round trip.
 *
 * The wire spelling is the trap the server documents: cache_read_per1k on the wire, the DB column
 * being cache_read_per_1k. Getting it wrong here fails silently - the field is optional, so a
 * misspelled key is dropped server-side and the operator watches their rate vanish.
 */
describe("prompt-cache rates round-trip through the draft", () => {
  it("sends the rates under the wire spelling, not the column spelling", () => {
    const req = draftToRequest(base({ cache_read_per1k: "0.00025", cache_write_per1k: "0.00125" }));
    expect(req.cache_read_per1k).toBe(0.00025);
    expect(req.cache_write_per1k).toBe(0.00125);
    expect(Object.keys(req)).toContain("cache_read_per1k");
    expect(Object.keys(req)).not.toContain("cache_read_per_1k");
  });

  it("sends null for a blank rate - undeclared, which is NOT zero", () => {
    // Zero would mean "cached tokens are free"; null means "no rate declared", and the gateway
    // then prices them at the full input rate. Collapsing the two would understate cost.
    const req = draftToRequest(base({ cache_read_per1k: "", cache_write_per1k: "" }));
    expect(req.cache_read_per1k).toBeNull();
    expect(req.cache_write_per1k).toBeNull();
  });

  it("carries a declared rate back into the draft so an edit cannot silently wipe it", () => {
    // The server's PUT is a full replace, so a field the draft forgets is a field the edit deletes.
    const draft = fromModel({
      id: "m1", provider_name: "openai", model_id: "gpt-4o", aliases: null,
      input_per1k: 0.0025, output_per1k: 0.01, cache_read_per1k: 0.00025, cache_write_per1k: 0.00125,
      context_window: null, max_output: null, capabilities: null, fallback_model: null,
      enabled: true, deprecated_at: null, tags: null, lifecycle: "ACTIVE", retirement_date: null,
      successor_model: null, family: null, created_at: "2026-08-01T00:00:00Z",
      updated_at: "2026-08-01T00:00:00Z",
    });
    expect(draft.cache_read_per1k).toBe("0.00025");
    expect(draftToRequest(draft).cache_write_per1k).toBe(0.00125);
  });
});
