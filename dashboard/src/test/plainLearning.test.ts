import { describe, expect, it } from "vitest";
import { convergence } from "@/lib/beta";
import { inWords, overlaps, plainBelief, plainSpread, spreadInWords } from "@/lib/plainLearning";
import { demoStart, demoSteps, DEMO_SEED } from "@/lib/learnDemo";
import type { ArmBelief } from "@/lib/bandit";

/**
 * The plain-language layer, and the demonstration behind it.
 *
 * <p>These pages were never wrong; they were unreadable to anyone who had not read a bandit paper,
 * because the jargon led and every plain sentence sat one click inside a collapsed disclosure. The
 * fix is generated copy, which means the copy is now code and can be held to the same two rules the
 * hand-written copy was held to. Both are pinned here:
 *
 * <ul>
 *   <li><b>Attribution, never verdict (Ruling E).</b> No generated sentence may say a model is best
 *       or that the router chose correctly. The router cannot see how the models it skipped would
 *       have done, so that claim is unavailable at any confidence.</li>
 *   <li><b>Evidence before rank.</b> Every branch states the count. A sentence that names a leader
 *       without saying how many calls stand behind it is the specific way this page misleads.</li>
 * </ul>
 */

const arm = (name: string, alpha: number, beta: number): ArmBelief =>
  // seeded/live: main's warm-start split. Nothing here is seeded, so the whole belief less the
  // Beta(1,1) prior is observed traffic.
  ({ arm: name, alpha, beta, mean: alpha / (alpha + beta),
     seeded_observations: 0, live_observations: Math.max(0, alpha + beta - 2) });

const read = (arms: ArmBelief[]) => plainBelief(arms, convergence(arms).state);
const all = (r: { headline: string; because: string; caution: string | null }) =>
  [r.headline, r.because, r.caution ?? ""].join(" ");

describe("the belief, in a sentence", () => {
  it("never calls a model best, however settled the workload is", () => {
    // The whole point of Ruling E. A converged workload is where the temptation is strongest.
    const r = read([arm("small", 300, 120), arm("large", 30, 40)]);
    expect(r.headline).toMatch(/settled on small/);
    expect(all(r)).not.toMatch(/\bbest\b|\bwinner\b|\bcorrect\b|\boptimal\b/i);
  });

  it("states the count in every branch, including the settled one", () => {
    for (const arms of [
      [arm("a", 300, 120), arm("b", 30, 40)],      // converged
      [arm("a", 22, 14), arm("b", 20, 16)],        // exploring
      [arm("a", 4, 3), arm("b", 3, 4)],            // thin
      [arm("a", 40, 12)],                          // single
    ]) {
      expect(all(read(arms)), arms.map((x) => x.arm).join()).toMatch(/\d+ (finished |scored )?calls?/);
    }
  });

  it("refuses to quote an average for a model that has never been called", () => {
    // Beta(1,1) has a mean of 0.50, and printing that beside a measured average would present the
    // starting assumption as a result - the exact misreading the cold-start language exists to stop.
    const r = read([arm("tried", 30, 12), arm("untried", 1, 1)]);
    expect(r.because).toContain("only tried has been scored");
    expect(r.because).not.toMatch(/0\.50 for untried/);
  });

  it("calls two models tied when they round to the same score, rather than ranking on noise", () => {
    const r = read([arm("a", 21, 22), arm("b", 22, 23)]);
    expect(r.because).toMatch(/are both averaging/);
  });

  it("leads with the count, not the order, while the evidence is thin", () => {
    const r = read([arm("a", 6, 3), arm("b", 3, 4)]);
    expect(r.headline).toMatch(/too early/i);
    expect(r.caution).toMatch(/reorder/);
  });

  it("says nothing was learned when nothing was called, and does not draw a ranking from priors", () => {
    const r = read([arm("a", 1, 1), arm("b", 1, 1)]);
    expect(r.headline).toMatch(/has not scored a single call/);
    expect(r.because).toMatch(/blank assumption/);
  });

  it("frames ongoing exploration as the router working, because operators read it as a fault", () => {
    const r = read([arm("a", 40, 34), arm("b", 38, 36)]);
    expect(r.headline).toMatch(/cannot tell these two models apart/);
    expect(r.caution).toMatch(/working, not failing/);
  });
});

describe("the traffic trend, in a sentence", () => {
  const spread = (o: Partial<Parameters<typeof plainSpread>[0]> = {}) => plainSpread({
    entropyFirst: 0.98, entropyLast: 0.3, state: "converged", topArm: "small",
    topShare: 0.85, arms: 2, ...o,
  });

  it("describes where traffic went and never why it was right", () => {
    const r = spread();
    expect(r.headline).toMatch(/made up its mind/);
    expect(all(r)).not.toMatch(/\bbest\b|\bcorrect\b|\bshould\b/i);
  });

  it("defends permanent exploration, which otherwise reads as a stuck router", () => {
    const r = spread({ state: "exploring", entropyFirst: 0.96, entropyLast: 0.94, topShare: 0.55 });
    expect(r.caution).toMatch(/quietly got worse/);
  });

  it("says nothing about the unsettled tail, which the chart says beside the shading itself", () => {
    // It used to be said twice per card - once here at the top and once under the chart. The one
    // under the chart is the one worth keeping: it sits next to the grey it is describing, and it
    // can name the actual threshold. A summary repeating it above adds nothing but height.
    for (const state of ["converged", "narrowing"] as const) {
      expect(spread({ state }).caution).toBeNull();
    }
  });

  it("makes no convergence claim about a workload with one model", () => {
    const r = spread({ arms: 1, topShare: 1 });
    expect(r.because).toMatch(/no split to watch/);
  });
});

describe("the phrasings", () => {
  it("turns a share into something said out loud, not a percentage to be checked", () => {
    expect(inWords(0.8)).toBe("about 4 in 5 calls");
    expect(inWords(0.5)).toBe("about half the calls");
    expect(inWords(0.99)).toBe("essentially every call");
  });

  it("anchors entropy at both ends, which is what a bare 0.31 fails to do", () => {
    expect(spreadInWords(1)).toBe("split evenly across the models");
    expect(spreadInWords(0.1)).toBe("almost entirely on one model");
  });
});

describe("overlap - the comparison the interval view exists to make", () => {
  it("calls a wide gap between two barely-watched models a tie", () => {
    // means 0.57 and 0.43, which LOOKS decisive, on seven calls each. It is not.
    expect(overlaps(arm("a", 4, 3), arm("b", 3, 4))).toBe(true);
  });

  it("separates them once the calls are there", () => {
    expect(overlaps(arm("a", 400, 300), arm("b", 300, 400))).toBe(false);
  });
});

describe("the demonstration", () => {
  it("is deterministic, so 'Start over' restarts the same run rather than rolling new dice", () => {
    const a = demoSteps(demoStart(), 60);
    const b = demoSteps(demoStart(), 60);
    expect(a.arms.map((x) => [x.alpha, x.beta])).toEqual(b.arms.map((x) => [x.alpha, x.beta]));
    expect(demoStart().seed).toBe(DEMO_SEED);
  });

  it("still cannot separate the two models after a hundred calls - that IS the lesson", () => {
    // A demo whose winner is obvious in ten calls teaches that certainty is cheap. It is not: these
    // two are ten points apart, and ten points takes hundreds of calls. This assertion is the
    // reason the seed is pinned rather than random.
    const s = demoSteps(demoStart(), 100);
    expect(convergence(s.arms).state).toBe("exploring");
    expect(Math.min(...s.arms.map((a) => a.served))).toBeGreaterThan(30); // both genuinely tried
  });

  it("does settle, on the cheaper model, given enough calls", () => {
    const s = demoSteps(demoStart(), 500);
    expect(convergence(s.arms).state).toBe("converged");
    expect(plainBelief(
      s.arms.map((a) => arm(a.name, a.alpha, a.beta)), convergence(s.arms).state,
    ).headline).toMatch(/settled on small-fast/);
  });

  it("never starves the model it likes less, which is the exploration floor being visible", () => {
    const s = demoSteps(demoStart(), 500);
    expect(s.arms[1].served).toBeGreaterThan(20);
  });

  it("only ever moves one tally by one, per call", () => {
    const before = demoStart();
    const after = demoSteps(before, 1);
    const moved = after.arms.filter((a, i) =>
      a.alpha !== before.arms[i].alpha || a.beta !== before.arms[i].beta);
    expect(moved).toHaveLength(1);
    expect(moved[0].alpha + moved[0].beta).toBe(3);   // Beta(1,1) plus exactly one outcome
  });
});
