import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { BetaCurve } from "@/components/observe/BetaCurve";
import { ProvenanceChip } from "@/components/observe/reward";
import { cn } from "@/lib/utils";
import { betaMean, parsePosteriors, type Decision, type PosteriorArm } from "@/lib/decisions";
import { observations } from "@/lib/beta";
import { Check } from "lucide-react";

/**
 * P6a — the decision detail panel: the row's two "why"s expanded one click deep.
 *   · Why THIS model — the belief snapshot (per-arm Beta curves), narrated by provenance.
 *   · Why THIS reward — the component breakdown with weights, or the honest pending note.
 * Rendered in the app's Dialog (its established detail-panel primitive; the approved mockup drew a
 * right-drawer — normalized to the shipped modal treatment, same content and states).
 */
export function DecisionDetail({ decision, onClose }: { decision: Decision | null; onClose: () => void }) {
  return (
    <Dialog open={!!decision} onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent className="max-w-xl">
        {decision && (
          <>
            <DialogHeader>
              <DialogTitle className="flex items-center gap-2">
                <span className="font-data text-[15px]">{decision.action}</span>
                <ProvenanceChip provenance={decision.provenance} />
              </DialogTitle>
            </DialogHeader>
            <p className="-mt-1 font-data text-[12px] text-ink-faint">
              {new Date(decision.ts).toLocaleString()} | {decision.task_type ?? "-"} | {decision.decision_id}
            </p>

            <WhyModel decision={decision} />
            <div className="my-4 border-t border-hairline" />
            <WhyReward decision={decision} />
            <div className="my-4 border-t border-hairline" />
            <Meta decision={decision} />
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

/** Why this model — the per-arm belief at decision time, narrated by provenance. */
function WhyModel({ decision }: { decision: Decision }) {
  const snapshot = parsePosteriors(decision.posteriors);
  const arms=useCollection<string|PosteriorArm>(snapshot?.arms??[],p=>typeof p==="string"?p:p.arm);
  return (
    <section className="mt-4">
      <SectionTitle>Why this model</SectionTitle>
      {snapshot&&<CollectionBrowser collection={arms} label="recorded decision arms"/>}
      {snapshot === null ? (
        <p className="text-[12.5px] leading-relaxed text-ink-soft">
          No belief snapshot was recorded for this decision - the posteriors column was empty or unreadable.
          Nothing is drawn rather than a guessed curve.
        </p>
      ) : snapshot.kind === "lints" ? (
        // Ruling H, as BeliefState applies it: a LinTS snapshot is a linear model per arm
        // (θ̂ + Cholesky factor), not a Beta. Drawing it as a Beta would be a fabricated curve,
        // so the arms are named and the shape is disclosed instead.
        <>
          <p className="text-[12.5px] leading-relaxed text-ink-soft">
            This decision was routed by LinTS, the contextual sampler. Its belief is a linear model
            per arm rather than a single Beta, so there is no curve to draw here - the snapshot is
            recorded for offline reconstruction, not for this view.
          </p>
          <p className="mt-2 text-[12px] text-ink-faint">
            Arms considered: <span className="font-data">{arms.visible.map(p=>typeof p==="string"?p:p.arm).join(", ")}</span>
          </p>
          <p className="mt-2 text-[12px] leading-relaxed text-ink-soft">{narrate(decision)}</p>
        </>
      ) : (
        <>
          <div className="space-y-1">
            {arms.visible.filter((p):p is Exclude<typeof p,string>=>typeof p!=="string").map((p) => {
              const chosen = p.arm === decision.action;
              const hasBelief = p.a != null && p.b != null;
              return (
                <div key={p.arm} className="flex flex-wrap items-center gap-2.5 py-1">
                  <div className="flex w-[150px] flex-none items-center gap-1.5">
                    <Check aria-hidden className={cn("size-3.5", chosen ? "text-primary-deep" : "opacity-0")} />
                    <span className={cn("truncate font-data text-[12px]", chosen ? "text-ink" : "text-ink-soft")}>{p.arm}</span>
                  </div>
                  {hasBelief
                    ? <BetaCurve a={p.a!} b={p.b!} chosen={chosen} />
                    : <span className="w-[132px] flex-none text-[11px] text-ink-faint">no belief</span>}
                  <span className="w-[70px] flex-none font-data text-[11.5px] text-ink-soft"
                    title={hasBelief
                      ? `Posterior mean μ = α/(α+β) of Beta(α=${p.a}, β=${p.b}) at decision time`
                      : undefined}>
                    {hasBelief ? betaMean(p.a!, p.b!).toFixed(2) : ""}
                  </span>
                  <span className="w-[92px] flex-none font-data text-[11.5px] text-ink-faint"
                    title="How many recorded outcomes this belief rested on: α+β-2, since the flat Beta(1,1) prior is not evidence.">
                    {hasBelief ? (() => {
                      const n = observations(p.a!, p.b!);
                      return n === 0 ? "no outcomes" : `${n} outcome${n === 1 ? "" : "s"}`;
                    })() : ""}
                  </span>
                </div>
              );
            })}
          </div>
          <p className="mt-1.5 text-[11px] leading-relaxed text-ink-faint">
            The score is the reward the router expected from that arm at this moment, 0 to 1, and the
            count is how many outcomes it rested on. A score from one or two outcomes carries almost
            no information - the curve is nearly as wide as the axis. The underlying Beta(α, β) for
            each arm is in the score's tooltip.
          </p>
          <p className="mt-2 text-[12px] leading-relaxed text-ink-soft">{narrate(decision)}</p>
        </>
      )}
    </section>
  );
}

function narrate(d: Decision): string {
  switch (d.provenance) {
    case "uniform_prior":
      return "No belief yet for this workload - every arm sits at the flat Beta(1,1) starting "
        + "assumption, so no arm was favored and the draw was effectively a coin toss.";
    case "exploration_floor":
      return `The exploration floor forced a non-greedy pick: the router chose ${d.action} to keep learning, even though it was not the highest-mean arm.`;
    case "posterior":
      return `The router sampled one draw per arm from its current belief and took the highest - ${d.action}.`;
    case "cost":
      return `A lowest-cost group: the gateway sampled each member's observed cost per completed call and took the `
        + `cheapest draw - ${d.action}. This belief lives in the gateway, not the policy service, so no posterior `
        + "snapshot or reward is recorded for it.";
    default:
      return "This decision was made by a static strategy, so there is no bandit belief behind it.";
  }
}

/** Why this reward — the weighted component breakdown, or the honest pending note. */
function WhyReward({ decision }: { decision: Decision }) {
  const settled = decision.reward_at != null;
  const comps = decision.reward_components;

  if (!settled || decision.reward === null) {
    return (
      <section>
        <SectionTitle>Why this reward</SectionTitle>
        <p className="text-[12.5px] leading-relaxed text-ink-soft">
          The outcome has not landed yet. <span className="font-data text-[11.5px]">reward_at</span> is null -
          the decision is recorded, the reward update has not arrived. Shown as pending, never as a zero.
        </p>
      </section>
    );
  }

  const zero = decision.reward === 0;
  const keys = comps ? Object.keys(comps) : [];
  return (
    <section>
      <SectionTitle>Why this reward</SectionTitle>
      {keys.length === 0 ? (
        <p className="text-[12.5px] leading-relaxed text-ink-soft">
          No component breakdown was recorded for this settled reward.
        </p>
      ) : (
        <div className="space-y-1.5">
          {keys.map((k) => {
            const v = comps![k];
            const w = decision.weights?.[k];
            const pct = Math.round(Math.min(Math.max(v, 0), 1) * 100);
            const penalty = k === "error_penalty";
            return (
              <div key={k} className="flex items-center gap-2.5">
                <span className="w-[96px] flex-none text-[12px] text-ink-soft">{k}</span>
                <span className="h-1.5 flex-1 overflow-hidden rounded-full bg-hairline">
                  <span className={cn("block h-full rounded-full", penalty ? "bg-danger" : "bg-primary")}
                    style={{ width: `${pct}%` }} />
                </span>
                <span className="w-[36px] flex-none text-right font-data text-[12px] text-ink">{v.toFixed(2)}</span>
                <span className="w-[46px] flex-none text-right font-data text-[11px] text-ink-faint">
                  {w != null ? `w ${w.toFixed(2)}` : "-"}
                </span>
              </div>
            );
          })}
        </div>
      )}
      <div className="mt-2.5 flex items-center justify-between border-t border-hairline pt-2.5">
        <span className="text-[12px] text-ink-soft">reward = weighted mean</span>
        <span className={cn("font-data text-[15px] font-medium", zero ? "text-danger" : "text-ink")}>
          {decision.reward.toFixed(2)}
        </span>
      </div>
      <p className="mt-2 text-[12px] leading-relaxed text-ink-soft">
        {zero
          ? "The request failed, so error_penalty short-circuits the whole reward to a genuine 0.00 - a real settled value, not a pending gap."
          : "Weighted mean over the components present. "}
        Weights are read for this decision's tenant and reflect the <b className="font-medium text-ink">active</b> config,
        not necessarily the config at decision time.
      </p>
    </section>
  );
}

function Meta({ decision }: { decision: Decision }) {
  const items: [string, string][] = [
    ["candidates", decision.candidate_count != null ? String(decision.candidate_count) : "-"],
    ["propensity", decision.propensity != null ? decision.propensity.toFixed(3) : "null (posterior draw)"],
    ["params_version", decision.params_version != null ? String(decision.params_version) : "-"],
    ["strategy", decision.strategy],
  ];
  return (
    <dl className="flex flex-wrap gap-x-6 gap-y-2">
      {items.map(([k, v]) => (
        <div key={k} className="flex items-baseline gap-1.5">
          <dt className="font-data text-[11px] text-ink-faint">{k}</dt>
          <dd className="font-data text-[11.5px] text-ink-soft">{v}</dd>
        </div>
      ))}
    </dl>
  );
}

function SectionTitle({ children }: { children: React.ReactNode }) {
  return <div className="mb-2 text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">{children}</div>;
}
