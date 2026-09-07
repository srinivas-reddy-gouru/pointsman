import { betaBand, betaMean, observations, THIN_EVIDENCE_BELOW } from "@/lib/beta";
import type { ConvergenceState } from "@/lib/beta";
import type { ArmBelief } from "@/lib/bandit";
import { CONVERGED_BELOW, type ShareConvergence } from "@/lib/convergence";

/**
 * The learning pages in the reader's words rather than the algorithm's.
 *
 * <h2>What was wrong, precisely</h2>
 *
 * <p>Nothing on Belief state or Convergence was inaccurate. Every explanation a reader needs was
 * already written, and written well. The failure was ORDER and VOCABULARY: a first-time reader
 * landed on a page called "Belief state", showing overlapping probability densities, over a row
 * reading <code>gpt-4o-mini 0.86 +/-0.12 from 214 outcomes</code> - with all of the teaching folded
 * into a disclosure that is closed by default. The page opened in the vocabulary of the person who
 * built it, and every plain-language sentence was one click further away than the jargon.
 *
 * <p>So this module holds the sentence a page should lead with. It derives every claim from the
 * SAME numbers the chips and charts derive theirs from, which is the point: the plain reading and
 * the technical reading cannot drift apart, because there is only one calculation. If the chip says
 * converged, the sentence says settled, and both are reading {@code convergence()}.
 *
 * <h2>The two rules the copy here keeps</h2>
 *
 * <p><b>Attribution, never verdict (Ruling E).</b> "The router sends most of this work to X" is an
 * observation about traffic. "X is the best model for this work" is a verdict about a
 * counterfactual - how the arms it did not pick would have done - which this data does not hold and
 * this router cannot see. Every sentence below is the first kind. That constraint is why the
 * headlines say "has settled on" and "favours", and never "found the best" or "picked the winner".
 *
 * <p><b>Evidence is stated before rank.</b> A reader who takes an ordering seriously without seeing
 * the count behind it is the single most common way a page like this misleads. So the count is not
 * a footnote to the sentence; it IS the sentence, in every branch.
 */

/** How the plain-language block reads: a claim, its grounds, and any reason to distrust it. */
export interface PlainReading {
  /** The one sentence a reader should leave with. Never a verdict about model quality. */
  headline: string;
  /** What that claim rests on - the count, the gap, the traffic split. */
  because: string;
  /** Present only when the reading should NOT yet be acted on. Null when there is no caveat. */
  caution: string | null;
}

/**
 * A rate as a person says it out loud.
 *
 * <p>"78%" is precise and reads as a measurement to be checked; "about 4 in 5 calls" reads as a
 * fact about the world and lands without arithmetic. The page shows both - this for the sentence,
 * the percentage in the legend - because they are for different readers on different errands.
 */
export function inWords(share: number): string {
  if (share >= 0.97) return "essentially every call";
  if (share >= 0.83) return "about 9 in 10 calls";
  if (share >= 0.70) return "about 4 in 5 calls";
  if (share >= 0.58) return "roughly 2 in 3 calls";
  if (share >= 0.42) return "about half the calls";
  if (share >= 0.28) return "about a third of the calls";
  if (share >= 0.15) return "about 1 in 5 calls";
  if (share > 0) return "a small share of the calls";
  return "none of the calls";
}

/**
 * The belief on one workload, in a sentence.
 *
 * <p>Branches on the three things that actually change what a reader should do: whether anything
 * has been watched at all, whether the evidence is thin enough that the order is close to
 * arbitrary, and whether the leader has pulled clear of the field.
 */
export function plainBelief(arms: ArmBelief[], state: ConvergenceState): PlainReading {
  const ranked = [...arms].sort((p, q) => betaMean(q.alpha, q.beta) - betaMean(p.alpha, p.beta));
  const total = arms.reduce((s, a) => s + observations(a.alpha, a.beta), 0);
  const leader = ranked[0];
  const n = arms.length;
  const models = n === 2 ? "both models" : `${n} model${n === 1 ? "" : "s"}`;

  if (total === 0) {
    return {
      headline: `The router has not scored a single call here yet.`,
      because: `${n === 2 ? "Both models" : `All ${models}`} start from the same blank assumption, so what is drawn here is `
        + `the starting point, not something learned. The router has to send work to a model before it `
        + `can believe anything about it.`,
      caution: null,
    };
  }

  const thin = total < THIN_EVIDENCE_BELOW;
  const leaderN = observations(leader.alpha, leader.beta);

  /*
   * The comparison clause quotes averages, so it may only name models that HAVE one. An arm with
   * zero outcomes sits at the flat prior, whose mean is 0.50 - printing that beside a measured
   * average would present the starting assumption as a result, which is the exact misreading the
   * cold-start language elsewhere on the page exists to prevent. And when the two round to the same
   * two decimals, naming one of them "ahead" reads as a broken ranking; they are tied on the page's
   * own precision, so the sentence says tied.
   */
  const scored = ranked.filter((a) => observations(a.alpha, a.beta) > 0);
  let compare = ".";
  if (scored.length >= 2) {
    const [top, second] = scored;
    const tm = betaMean(top.alpha, top.beta).toFixed(2);
    const sm = betaMean(second.alpha, second.beta).toFixed(2);
    compare = tm === sm
      ? `; ${top.arm} and ${second.arm} are both averaging ${tm}.`
      : `; ${top.arm} is averaging ${tm} against ${sm} for ${second.arm}.`;
  } else if (scored.length === 1) {
    compare = `; only ${scored[0].arm} has been scored so far, at `
      + `${betaMean(scored[0].alpha, scored[0].beta).toFixed(2)}.`;
  }
  const grounds = `Scored from ${total} finished call${total === 1 ? "" : "s"} across ${models}`
    + compare;

  if (thin) {
    return {
      headline: `Too early to read anything into this order.`,
      because: grounds,
      caution: `Under ${THIN_EVIDENCE_BELOW} calls, each score can still move further than the gap `
        + `between them. The next few dozen calls could reorder this list, and that is a fact about `
        + `counting rather than a fault in the router.`,
    };
  }

  if (state === "single") {
    return {
      headline: `Only one model is in the running for this work.`,
      because: `${leader.arm} has served all ${leaderN} scored call${leaderN === 1 ? "" : "s"}. `
        + `With nothing to compare against, there is no preference here to settle.`,
      caution: null,
    };
  }

  if (state === "converged") {
    return {
      headline: `The router has settled on ${leader.arm} for this work.`,
      because: `${grounds} The gap is now wider than the uncertainty on either score, so the router `
        + `sends most of this work to ${leader.arm} and only samples the others occasionally.`,
      caution: null,
    };
  }

  if (state === "narrowing") {
    return {
      headline: `${leader.arm} is pulling ahead, but it is not settled yet.`,
      because: `${grounds} The gap is real but still close to the uncertainty on the two scores, so `
        + `the router is leaning toward ${leader.arm} while continuing to try the others.`,
      caution: null,
    };
  }

  return {
    headline: `The router still cannot tell these ${n === 2 ? "two models" : `${n} models`} apart.`,
    because: `${grounds} Their ranges overlap, so whatever gap you can see between the scores is `
      + `inside the noise.`,
    caution: `This is the router working, not failing. It keeps splitting the work while the `
      + `outcomes look the same, because that is the only way to find a difference if there is one.`,
  };
}

/**
 * How spread out the traffic is, as a phrase.
 *
 * <p>Share entropy lands on [0,1] and is the right number to compute; it is a poor number to READ.
 * "0.31" carries no intuition and, worse, invites the reader to interpolate between two values they
 * cannot anchor. The phrase can be anchored, and the number stays beside it for anyone who wants it.
 */
export function spreadInWords(entropy: number): string {
  if (entropy >= 0.9) return "split evenly across the models";
  if (entropy >= CONVERGED_BELOW) return "spread across several models";
  if (entropy >= 0.25) return "mostly going to one model";
  if (entropy > 0) return "almost entirely on one model";
  return "entirely on one model";
}

/**
 * The traffic trend on one workload, in a sentence.
 *
 * <p>Deliberately says "sends" and "favours" rather than "chose correctly". Share-shift is a record
 * of where traffic went. The counterfactual - what the models it skipped would have scored - is not
 * in this data, so no sentence here may imply it.
 */
export function plainSpread(args: {
  entropyFirst: number;
  entropyLast: number;
  state: ShareConvergence;
  topArm: string | null;
  topShare: number;
  arms: number;
}): PlainReading {
  const { entropyFirst, entropyLast, state, topArm, topShare, arms } = args;

  if (!topArm || arms === 0) {
    return {
      headline: `No routing decisions landed in this window.`,
      because: `There is nothing to chart until this workload is routed by a learning strategy.`,
      caution: null,
    };
  }

  if (arms === 1) {
    return {
      headline: `All of this work went to ${topArm}.`,
      because: `Only one model was in the running, so there is no split to watch and nothing to `
        + `settle.`,
      caution: null,
    };
  }

  const now = `Traffic is now ${spreadInWords(entropyLast)}, with ${inWords(topShare)} going to `
    + `${topArm}.`;

  if (state === "converged") {
    return {
      headline: `The router has made up its mind here.`,
      because: `${now} It started ${spreadInWords(entropyFirst)} and narrowed from there.`,
      caution: null,
    };
  }
  if (state === "narrowing") {
    return {
      headline: `The router is making up its mind.`,
      because: `${now} It was ${spreadInWords(entropyFirst)} at the start of this window, so the `
        + `split is tightening but has not landed.`,
      caution: null,
    };
  }
  return {
    headline: `The router is still spreading this work around.`,
    because: `${now} That is about where it started, so nothing has separated far enough yet for `
      + `the router to act on.`,
    caution: `A learner that never explores stops noticing a model that has quietly got worse, so `
      + `some spread is meant to be here permanently.`,
  };
}

/**
 * Whether two models' ranges overlap - the one comparison the interval view exists to make.
 *
 * <p>Two scores 0.15 apart, each carrying a band of +/-0.20, are not ranked. The number line makes
 * that visible; this makes it assertable, so the page can say it in words as well as draw it.
 */
export function overlaps(a: ArmBelief, b: ArmBelief): boolean {
  const [lowA, highA] = [betaMean(a.alpha, a.beta) - betaBand(a.alpha, a.beta),
                         betaMean(a.alpha, a.beta) + betaBand(a.alpha, a.beta)];
  const [lowB, highB] = [betaMean(b.alpha, b.beta) - betaBand(b.alpha, b.beta),
                         betaMean(b.alpha, b.beta) + betaBand(b.alpha, b.beta)];
  return lowA <= highB && lowB <= highA;
}
