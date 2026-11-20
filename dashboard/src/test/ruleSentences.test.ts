import { describe, it, expect } from "vitest";
import { foldWarnPairs, foldsInto, ruleSentence } from "@/lib/ruleSentences";
import type { LimitRule } from "@/lib/rules";

/**
 * The sentence grammar's pins - the design's own four example sentences, byte-exact, plus the
 * fold predicate from both sides. Named mutations, each proven RED against the built module:
 *  - M-FOLD-EXACT   - the predicate is exact (same governs/counts/per/window, warn lower);
 *                     loosen any clause (e.g. drop the window comparison) and the near-miss
 *                     pair collapses when it must not -> red
 *  - M-ASCII        - the sentences are plain ASCII; reintroduce a glyph -> red
 */

const W_CAL_MONTH = { kind: "calendar" as const, count: 1, unit: "month", anchor_zone: "UTC", anchor_reset_time: "00:00", anchor_day: 1 };
const W_CAL_DAY = { kind: "calendar" as const, count: 1, unit: "day", anchor_zone: "UTC", anchor_reset_time: "00:00", anchor_day: null };

const rule = (over: Partial<LimitRule>): LimitRule => ({
  id: over.id ?? crypto.randomUUID(),
  applies_when: {}, count_by: [], amount: "cost", budget: 100,
  window: W_CAL_MONTH, action: "block",
  inherited: false, ...over,
});

describe("the design's example sentences, byte-exact", () => {
  it("a scope budget with a folded warn", () => {
    const block = rule({ budget: 4000 });
    expect(ruleSentence(block, "Health", 3000))
      .toBe("Health may spend $4,000 per calendar month, warning at $3,000.");
  });

  it("a per-person daily share", () => {
    const perPerson = rule({ count_by: ["principal"], budget: 300, window: W_CAL_DAY });
    expect(ruleSentence(perPerson, "This organization"))
      .toBe("Each person may spend $300 per day.");
  });

  it("a model-qualified budget", () => {
    const model = rule({ applies_when: { model: "the-expensive-model" }, budget: 500 });
    expect(ruleSentence(model, "This organization"))
      .toBe("Traffic to the-expensive-model may spend $500 per calendar month.");
  });

  it("an agent session ceiling with its halt", () => {
    const session = rule({
      count_by: ["credential", "session"], budget: 5,
      action: "halt_session", action_duration_seconds: 600,
    });
    expect(ruleSentence(session, "This organization"))
      .toBe("Each agent session may spend $5 per calendar month, then stops for 10 minutes.");
  });

  it("the other rungs say what they do", () => {
    expect(ruleSentence(rule({ amount: "requests", budget: 100,
      window: { kind: "rolling", count: 1, unit: "minute" }, action: "throttle" }), "This app"))
      .toBe("This app may send 100 requests per minute, then slows down.");
    expect(ruleSentence(rule({ action: "degrade", degrade_to: "m-economy" }), "This app"))
      .toBe("This app may spend $100 per calendar month, then falls back to m-economy.");
    expect(ruleSentence(rule({ action: "warn", budget: 50 }), "This app"))
      .toBe("This app may spend $50 per calendar month, warning only.");
  });

  it("every sentence is plain ASCII (M-ASCII)", () => {
    const sentences = [
      ruleSentence(rule({ budget: 4000 }), "Health", 3000),
      ruleSentence(rule({ count_by: ["principal"], budget: 300, window: W_CAL_DAY }), "X"),
      ruleSentence(rule({ count_by: ["credential", "session"], budget: 5,
        action: "halt_session", action_duration_seconds: 600 }), "X"),
    ];
    for (const s of sentences) expect(s).toMatch(/^[\x20-\x7e]+$/);
  });
});

describe("the fold predicate is EXACT (M-FOLD-EXACT)", () => {
  const block = rule({ id: "b", budget: 4000 });

  it("same governs, counts, per and window with a lower warn number folds", () => {
    expect(foldsInto(rule({ id: "w", action: "warn", budget: 3000 }), block)).toBe(true);
  });

  it("a different window does not fold - the near-miss renders as two sentences", () => {
    expect(foldsInto(rule({ id: "w", action: "warn", budget: 3000, window: W_CAL_DAY }), block)).toBe(false);
  });

  it("a warn number NOT lower does not fold", () => {
    expect(foldsInto(rule({ id: "w", action: "warn", budget: 5000 }), block)).toBe(false);
  });

  it("a different per does not fold", () => {
    expect(foldsInto(rule({ id: "w", action: "warn", budget: 3000, count_by: ["principal"] }), block)).toBe(false);
  });

  it("foldWarnPairs: the pair becomes ONE rendered sentence, the near-miss stays TWO", () => {
    const pair = foldWarnPairs([block, rule({ id: "w", action: "warn", budget: 3000 })]);
    expect(pair).toHaveLength(1);
    expect(pair[0].warnAt).toBe(3000);

    const nearMiss = foldWarnPairs([block, rule({ id: "w2", action: "warn", budget: 3000, window: W_CAL_DAY })]);
    expect(nearMiss).toHaveLength(2);
    expect(nearMiss[0].warnAt).toBeUndefined();
  });
});
