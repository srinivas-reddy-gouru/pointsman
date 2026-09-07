import { betaBand, betaMean, observations, THIN_EVIDENCE_BELOW } from "@/lib/beta";
import { overlaps } from "@/lib/plainLearning";
import type { ArmBelief } from "@/lib/bandit";
import { cn } from "@/lib/utils";

/**
 * Each model's score with its margin of error, on one number line.
 *
 * <h2>Why this replaced the density curves as the default view</h2>
 *
 * <p>The overlaid Beta densities are the honest picture and they are the wrong FIRST picture. A
 * probability density is read by people who already know what one is; its vertical axis is
 * "density", which cannot be labelled in plain words because it is not a probability of anything a
 * reader can name. Two overlapping bell curves is the least legible possible way to answer the only
 * question this page exists to answer: which model is doing well, and does the router actually know
 * that yet.
 *
 * <p>An interval answers it directly, and it is the form every audience outside statistics has
 * already been trained on - a poll's margin of error, a drug trial's forest plot, the confidence
 * interval on an A/B test result. Dot with whiskers; whiskers that overlap mean you cannot tell
 * them apart. That single convention carries the entire lesson of this page, and it carries it to
 * someone who has never heard of a posterior.
 *
 * <p>The curves are not deleted - they are one toggle away, and they show something this view
 * genuinely cannot (the SHAPE of a belief, which is how a Beta with a=2,b=7 differs from a
 * symmetric one with the same spread). This is progressive disclosure, not simplification: the
 * plain form leads, the exact form is available, and both are drawn from the same alpha and beta.
 *
 * <h2>The leader strip</h2>
 *
 * <p>The pale vertical band is the leader's own range, continued down the chart. Any model whose
 * whisker touches it has not been distinguished from the leader, however far apart the two dots
 * look. That is the comparison a reader gets wrong by default - they compare dot to dot - so it is
 * drawn rather than left to be inferred, and {@code overlaps()} says it in words underneath.
 */
export function ScoreLine({ arms, label }: { arms: ArmBelief[]; label: string }) {
  const ranked = [...arms].sort((p, q) => betaMean(q.alpha, q.beta) - betaMean(p.alpha, p.beta));
  const leader = ranked[0];
  /*
   * The strip and the tie chip both mean "not yet told apart from the leader", which is only a
   * statement worth making about a leader that has been measured. An arm at the flat prior has a
   * band of roughly +/-0.58, so its strip covers the entire line and every other row "ties" with
   * it - a full-width wash of pale blue asserting nothing, over rows that already say they have
   * never been tried. So when the leader has no evidence, neither is drawn.
   */
  const leaderMeasured = observations(leader.alpha, leader.beta) > 0;
  const leaderLow = pct(betaMean(leader.alpha, leader.beta) - betaBand(leader.alpha, leader.beta));
  const leaderHigh = pct(betaMean(leader.alpha, leader.beta) + betaBand(leader.alpha, leader.beta));

  return (
    <div role="group" aria-label={`Scores with margin of error for ${label}`}>
      {ranked.map((a, i) => {
        const mean = betaMean(a.alpha, a.beta);
        const band = betaBand(a.alpha, a.beta);
        const n = observations(a.alpha, a.beta);
        const isLeader = i === 0;
        const tied = !isLeader && leaderMeasured && n > 0 && overlaps(a, leader);
        return (
          <div key={a.arm}
            data-testid={`scoreline-row-${a.arm}`}
            className="grid grid-cols-[minmax(88px,150px)_1fr] items-center gap-x-3 py-1.5 sm:grid-cols-[minmax(88px,150px)_1fr_auto]">
            <span className={cn("truncate font-data text-[12px]", isLeader ? "text-ink" : "text-ink-soft")}
              title={a.arm}>
              {a.arm}
            </span>

            {/* the number line: 0 on the left, 1 on the right */}
            <div className="relative h-6">
              {/* the leader's range, carried down every row - touching it means not yet told apart */}
              {leaderMeasured && (
                <div aria-hidden className="absolute inset-y-0 bg-primary/[0.07]"
                  style={{ left: `${leaderLow}%`, width: `${Math.max(0.5, leaderHigh - leaderLow)}%` }} />
              )}
              <div aria-hidden className="absolute inset-x-0 top-1/2 h-px -translate-y-1/2 bg-hairline" />
              {n === 0 ? (
                <span className="absolute left-1/2 top-1/2 -translate-x-1/2 -translate-y-1/2 whitespace-nowrap
                  rounded-full bg-surface px-2 py-0.5 text-[10.5px] text-ink-soft">
                  never tried yet
                </span>
              ) : (
                <>
                  {/* the margin of error */}
                  <div className={cn("absolute top-1/2 h-[7px] -translate-y-1/2 rounded-full",
                    isLeader ? "bg-primary/30" : "bg-ink-faint/25")}
                    style={{ left: `${pct(mean - band)}%`, width: `${pct(band * 2)}%` }} />
                  {/* the score itself */}
                  <div className={cn("absolute top-1/2 size-[11px] -translate-x-1/2 -translate-y-1/2 rounded-full border-2 border-ground",
                    isLeader ? "bg-primary" : "bg-ink-soft")}
                    style={{ left: `${pct(mean)}%` }}
                    title={`Beta(a=${fmt(a.alpha)}, b=${fmt(a.beta)}): mean ${mean.toFixed(3)}, `
                      + `band +/-${band.toFixed(3)} (2 sigma)`} />
                </>
              )}
            </div>

            <span className="col-start-2 flex flex-wrap items-baseline gap-x-2 text-[11.5px] sm:col-start-3 sm:justify-end">
              {n === 0 ? (
                <span className="text-ink-faint">no calls scored</span>
              ) : (
                <>
                  <span className={cn("font-data tabular-nums", isLeader ? "text-primary-deep" : "text-ink-soft")}>
                    {mean.toFixed(2)}
                  </span>
                  <span className="font-data tabular-nums text-ink-faint">+/-{band.toFixed(2)}</span>
                  <span className="text-ink-faint">from {n} call{n === 1 ? "" : "s"}</span>
                </>
              )}
              {n > 0 && n < THIN_EVIDENCE_BELOW && (
                <span className="rounded-full bg-warn/12 px-1.5 py-0.5 text-[10px] font-medium text-[#9a6516]">
                  too few to trust
                </span>
              )}
              {tied && (
                <span className="rounded-full bg-surface px-1.5 py-0.5 text-[10px] font-medium text-ink-soft"
                  title="This model's range overlaps the leader's, so the two have not been told apart.">
                  tied with {leader.arm}
                </span>
              )}
            </span>
          </div>
        );
      })}

      {/* the axis, told in the terms of the thing being measured */}
      <div className="mt-1 grid grid-cols-[minmax(88px,150px)_1fr] gap-x-3 sm:grid-cols-[minmax(88px,150px)_1fr_auto]">
        <span />
        <div className="flex justify-between border-t border-hairline pt-1 text-[10.5px] text-ink-faint">
          <span>0 - every call scored badly</span>
          <span className="hidden sm:inline">average score</span>
          <span>1 - every call scored well</span>
        </div>
      </div>
    </div>
  );
}

/** A [0,1] score as a percentage position on the line, clamped so a wide band cannot escape the box. */
function pct(v: number): number {
  return Math.min(100, Math.max(0, v * 100));
}

function fmt(v: number): string {
  return Number.isInteger(v) ? String(v) : v.toFixed(1);
}
