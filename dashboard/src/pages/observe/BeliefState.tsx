import { useServerCollection } from "@/lib/useRegistryPage";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Link } from "react-router-dom";
import { Camera, CloudOff, PowerOff, Triangle } from "lucide-react";
import { BetaOverlay, OverlayLegend } from "@/components/observe/BetaOverlay";
import { ScoreLine } from "@/components/observe/ScoreLine";
import { HowItLearns } from "@/components/observe/HowItLearns";
import { plainBelief } from "@/lib/plainLearning";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import { convergence, type ConvergenceState } from "@/lib/beta";
import { bandit, type CostMember, type CostScope, type Workload } from "@/lib/bandit";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import { THIN_EVIDENCE_BELOW } from "@/lib/beta";

/**
 * Observe › Belief state (P6b) — what the router believes RIGHT NOW, per workload. Reads
 * {@code GET /admin/bandit/state}, which reads the in-memory parameters registry. DISPLAY-ONLY.
 * Cross-tenant for an ADMIN, org-scoped for everyone else (the server injects the samplingKey prefix).
 *
 * The honest ceiling is stated on the page, not hidden: this is a SNAPSHOT, not a history. The
 * trajectory that produced these curves isn't stored anywhere, so no evolution chart is drawn — that
 * would require new time-series capture.
 */

const STATE_CHIP: Record<ConvergenceState, { label: string; cls: string }> = {
  converged: { label: "converged", cls: "bg-ok/12 text-[#0c7a5c]" },
  narrowing: { label: "narrowing", cls: "bg-primary-wash text-primary-deep" },
  exploring: { label: "still exploring", cls: "bg-warn/12 text-[#9a6516]" },
  single: { label: "only one model", cls: "bg-surface text-ink-soft" },
};

export default function BeliefState() {
  const { me } = useAuth();
  const qc=useQueryClient();
  const isOperator = me?.role === "ADMIN";

  const collection = useServerCollection(["bandit-state", me?.accountId, me?.orgId], bandit.page);
  const q = collection.query;

  const s = q.data;

  if (q.isError) return <QueryProblem title="Could not load beliefstate" onRetry={() => void q.refetch()} />;
  if (q.isLoading) return <QueryLoading label="Loading beliefstate..." />;

  return (
    <div className="mx-auto max-w-[1080px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Belief state</span>
      </div>
      <div className="mb-2 flex items-baseline gap-2.5 flex-wrap">
        <PageTitle page="belief" className="text-[23px] font-semibold tracking-tight text-ink">Belief state</PageTitle>
        <span className="font-data text-[12px] text-ink-faint">registry.current() | in-memory</span>
      </div>
      <p className="mb-3 max-w-[68ch] text-[15px] font-medium leading-relaxed text-ink">
        Which model the router is picking for each kind of work, and whether it has seen enough
        calls to be sure about it.
      </p>
      <p className="mb-4 max-w-[68ch] text-[13px] leading-relaxed text-ink-soft">
        Think of it the way you read a rating. Four and a half stars from six reviews and four
        stars from nine hundred are not the same claim, and the second is the one you would act on.
        Every model below carries both numbers: the score it is averaging, and how many finished
        calls that average rests on.
        {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
      </p>

      {s && <LivenessStrip state={s} loading={q.isLoading} />}

      <Button variant="outline" size="sm" disabled={q.isFetching} onClick={()=>{void q.refetch();void qc.invalidateQueries({queryKey:["bandit-arms"]});}}>Refresh learning snapshot</Button>
      <HowItLearns />
      <CollectionBrowser collection={collection} label="learning workloads" placeholder="Search sampling key or task" />

      <ReadingGuide summary="The words on this page, in plain terms">
        <Term label="Model, or arm">
          are the same thing. The literature calls each option an arm, after the levers on a row of
          slot machines, and the code still does. On screen it is the model the router can choose
          for this kind of work, so that is what these pages call it.
        </Term>
        <Term label="The score">
          beside each model is what calls to it have averaged, between 0 and 1. It combines latency,
          cost and any quality signal using this workload's reward weights, so a cheap fast model
          can out-score a stronger one. A 0.86 means recent calls to that model mostly scored well.
          It does not mean the model is 86% correct, and it cannot be compared against a score from
          a different workload, which may weigh those signals differently.
        </Term>
        <Term label="The +/- margin">
          is the part most worth reading, and it is what the bar around each dot is drawing. It is
          how far that score could still move as more calls land. Two models whose bars overlap have
          not been ranked, however far apart their dots look - the gap between them is inside the
          noise. The pale vertical stripe is the leading model's own range carried down the chart,
          so anything touching it has not yet been told apart from the leader.
        </Term>
        <Term label="Never tried yet">
          means zero scored calls. That model sits where every model starts, which is a blank
          assumption rather than a measurement, so it has no score to show. The router has to send
          work to a model before it can believe anything about it.
        </Term>
        <Term label="Too few to trust">
          flags a model under {THIN_EVIDENCE_BELOW} scored calls. Its margin is wide enough to
          swallow the distance to most of the field, so where it sits in the order is close to
          arbitrary. That is a fact about counting rather than a fault in the router, and it is the
          single most common way a page like this gets misread.
        </Term>
        <Term label="What this page will not tell you">
          is which model is best. The router only sees how the models it actually called turned out;
          it has no way to know how the ones it skipped would have done. So everything here is a
          record of where the work went and how it scored, never a verdict on the models themselves.
        </Term>
        <Term label="If you have read the bandit literature">
          here is the mapping, so nothing on this page is a black box. Each arm carries a Beta
          posterior over its reward rate, written Beta(α, β). The score is the posterior mean
          <span className="font-data"> μ = α/(α+β)</span>; the margin is
          <span className="font-data"> ±2σ</span>, where
          <span className="font-data"> σ = √(αβ / ((α+β)²(α+β+1)))</span>; and the call count is
          <span className="font-data"> α+β-2</span>, since every arm is seeded at the flat Beta(1,1)
          prior and a prior is not evidence. The router draws one sample per arm from these
          posteriors and takes the highest, which is Thompson sampling. "Show the full distributions"
          on any card draws those posteriors; the raw α and β are in each dot's tooltip.
        </Term>
      </ReadingGuide>

      {/* The three distinct truths, never collapsed into one "empty". */}
      {s && !s.enabled ? (
        <Panel icon={<PowerOff className="size-5" />} title="Bandit routing is switched off">
          No learner is running, so there is no belief to show. Traffic is routed by the static
          strategies instead. This is a configuration state - not a learner that failed to report.
        </Panel>
      ) : s && !s.fetched ? (
        <Panel icon={<CloudOff className="size-5" />} title="Learning hasn't arrived yet">
          The parameters registry is empty - <span className="font-data text-[12px]">current()</span> is
          null until the first successful poll of the policy service. No belief has been fetched, so
          there is nothing to draw. This is distinct from every arm sitting at a flat prior.
        </Panel>
      ) : s && !collection.pending && collection.visible.length === 0 ? (
        <Panel icon={<CloudOff className="size-5" />} title="No bandit-routed workloads yet">
          The router is learning, but nothing in {isOperator ? "any organization" : "your organization"} has
          been routed by a bandit strategy yet - so there are no workloads to believe anything about.
          Switch a route to a bandit strategy to populate this.
        </Panel>
      ) : (
        <div className="space-y-3">
          {collection.visible.map((w) => <WorkloadCard key={w.sampling_key} workload={w} showTenant={isOperator} />)}
        </div>
      )}

      {/* The honest ceiling — stated, not worked around with an invented chart. */}
      {s?.fetched && collection.visible.length > 0 && (
        <Note icon={<Camera className="size-4" />} tone="mute">
          This is the belief <em>right now</em> - a single snapshot from the in-memory registry, not a
          history. How each score got here is not stored, so this page cannot chart the journey.
          What it can show is where the traffic went along the way, which is{" "}
          <Link to="/observe/convergence" className="text-primary underline-offset-2 hover:underline">Convergence</Link>.
        </Note>
      )}

      <CostLearning showTenant={isOperator} />

      {/* Ruling H — LinTS is disclosed, never drawn as Beta. */}
      {!!s?.lints_key_count && s.lints_key_count > 0 && (
        <Note icon={<Triangle className="size-4" />} tone="violet">
          {s.lints_key_count} sampling key{s.lints_key_count === 1 ? "" : "s"} route via LinTS
          (contextual). Their state isn't a single Beta per arm - it's a linear model per arm - so it
          renders differently and isn't shown in this Beta view.
        </Note>
      )}
    </div>
  );
}

/**
 * What the lowest-cost groups (objective: cost) and cost-selected quality profiles have learned (16 Oct 2026). Not a
 * Beta: each member carries a learned multiplier on its declared-price estimate, the share of calls that completed and
 * the decayed observation count behind them. In-memory on this instance, so a restart begins again from declared
 * prices - the card says so rather than pretending to history.
 */
function CostLearning({ showTenant }: { showTenant: boolean }) {
  const { me } = useAuth();
  const collection = useServerCollection(["bandit-cost-state", me?.accountId, me?.orgId], async (page, size) => {
    const p = await bandit.costState(undefined, page, size); return { ...p, items: p.scopes, total: p.total_items };
  });
  const q = collection.query;
  if (q.isLoading) return null;
  if (q.isError || !q.data) {
    return <div className="mt-4"><QueryProblem title="Could not load cost learning" onRetry={() => void q.refetch()} /></div>;
  }
  const c = q.data;
  return (
    <section data-testid="cost-learning" className="mt-6">
      <div className="flex flex-wrap items-baseline gap-2.5">
        <h2 className="text-[15px] font-semibold text-ink">Cost learning</h2>
        <span className="text-[12px] text-ink-faint">lowest-cost groups and cost-selected quality profiles | in-memory</span>
      </div>
      <p className="mt-1 max-w-[68ch] text-[13px] leading-relaxed text-ink-soft">
        These learn inside the gateway, not in the policy service: each model's cost per completed call against what its
        declared price predicts. A restart starts again from declared prices.
      </p>
      <p data-testid="learn-from-direct" className="mt-1 text-[12px] text-ink-faint">
        Learning from direct model requests: <span className="font-data text-ink-soft">{c.learn_from_direct ?? "unknown"}</span>
        <span className="ml-1.5 rounded-[5px] bg-[#f2f0fb] px-1.5 py-px text-[9.5px] text-[#4a3a9c]">operator</span>
      </p>
      <CollectionBrowser collection={collection} label="cost learning scopes" hideSearch />
      {!collection.pending && collection.visible.length === 0 ? (
        <p data-testid="cost-learning-empty" className="mt-3 text-[13px] text-ink-soft">
          No lowest-cost group or cost-selected profile has served traffic {showTenant ? "on this instance" : "for your organization"} yet.
        </p>
      ) : (
        <div className="mt-3 space-y-3">
          {collection.visible.map((s) => <CostScopeCard key={`${s.kind}|${s.tenant}|${s.name}`} scope={s} showTenant={showTenant} />)}
          {c.total_items > collection.visible.length && (
            <p className="text-[12px] text-ink-faint">Showing {collection.visible.length} of {c.total_items}.</p>
          )}
        </div>
      )}
    </section>
  );
}

/** The cost column: the learned multiplier for a priced model, else what its price is. */
function costCell(m: CostMember): string {
  if (m.price === "free") return "free";
  if (m.price === "unknown") return "no price";
  return m.cost_vs_declared == null ? "-" : `${m.cost_vs_declared.toFixed(2)}x`;
}

function CostScopeCard({ scope, showTenant }: { scope: CostScope; showTenant: boolean }) {
  const learned = scope.members.filter((m) => m.cost_vs_declared != null && m.observations >= 0.05);
  // one row per DEPLOYMENT (provider and model), paged and searchable
  const members = useCollection(scope.members, m => `${m.provider}:${m.model}`);
  return (
    <div data-testid={`cost-scope-${scope.name}`} className="rounded-(--radius-control) border border-hairline bg-ground px-4 py-3">
      <div className="flex flex-wrap items-baseline gap-2">
        <span className="font-data text-[13px] font-medium text-ink">{scope.name}</span>
        <span className="rounded-full bg-surface px-2 py-0.5 text-[10.5px] text-ink-soft">
          {scope.kind === "group" ? "lowest-cost group" : "quality profile, selection: cost"}
        </span>
        {showTenant && <span className="font-data text-[11px] text-ink-faint">{scope.tenant ?? "every organization"}</span>}
      </div>
      <CollectionBrowser collection={members} label={`members of ${scope.name}`} />
      <table className="mt-2 w-full text-left text-[12.5px]">
        <thead><tr className="text-[11px] text-ink-faint">
          <th className="py-1 font-normal">Provider</th>
          <th className="py-1 font-normal">Model</th>
          <th className="py-1 text-right font-normal">Cost vs declared</th>
          <th className="py-1 text-right font-normal">Completed</th>
          <th className="py-1 text-right font-normal">Observations</th>
        </tr></thead>
        <tbody>{members.visible.map((m) => (
          <tr key={`${m.provider}:${m.model}`} className="border-t border-hairline">
            <td className="py-1.5 font-data">{m.provider}</td>
            <td className="py-1.5 font-data">{m.model}</td>
            <td className="py-1.5 text-right font-data">{costCell(m)}</td>
            <td className="py-1.5 text-right font-data">{Math.round(m.completed * 100)}%</td>
            <td className="py-1.5 text-right font-data">{m.observations < 0.05 ? "none yet" : m.observations.toFixed(1)}</td>
          </tr>
        ))}</tbody>
      </table>
      {learned.length > 0 && (
        <p className="mt-1.5 text-[11.5px] leading-relaxed text-ink-faint">
          A multiplier above 1 means calls to that model cost more than its declared price predicts (longer answers, more
          reasoning); below 1, less. Choices weigh this with each model's declared price, so the cheapest multiplier is not
          necessarily the model chosen.
        </p>
      )}
      {scope.members.some((m) => m.price === "free" || m.price === "unknown") && (
        <p data-testid="cost-price-note" className="mt-1.5 text-[11.5px] leading-relaxed text-ink-faint">
          A model declared at zero price is chosen as free; one with no declared price is chosen last and never treated as
          free. Neither has a multiplier, so only whether its calls completed is learned.
        </p>
      )}
    </div>
  );
}

function WorkloadCard({ workload: summary, showTenant }: { workload: Workload; showTenant: boolean }) {
  const { me } = useAuth();
  const [expanded,setExpanded]=useState((summary.arm_total??0)<=25);
  const c = useServerCollection(["bandit-arms", me?.accountId, summary.sampling_key], (page, size, search) =>
    bandit.arms(summary.sampling_key, page, size, search), summary.arm_total != null&&expanded);
  const workload = { ...summary, arms: c.query.data?.items ?? summary.arms };
  const incomplete = summary.arm_total != null && (!c.query.isSuccess || c.query.data.arm_total !== workload.arms.length);
  const conv = convergence(workload.arms);
  const chip = STATE_CHIP[conv.state];
  const reading = plainBelief(workload.arms, conv.state);
  const [showCurves, setShowCurves] = useState(false);

  if(!expanded) return <section className="rounded-(--radius-card) border border-hairline bg-ground p-4"><h2 className="font-medium">{summary.task_type}</h2><p className="break-all text-xs text-ink-faint">{showTenant?summary.sampling_key:summary.reward_composition}</p><p className="mt-2 text-xs">{summary.arm_total} arms. Inspect a bounded page to see their recorded scores.</p><Button className="mt-2" size="sm" variant="outline" onClick={()=>setExpanded(true)}>Inspect arms for {summary.task_type}</Button></section>;
  if (incomplete) return <section data-testid={`workload-${summary.task_type}`} className="rounded-(--radius-card) border border-hairline bg-ground p-4 space-y-3">
    <h2 className="font-medium">{summary.task_type}</h2>
    <p className="break-all text-xs text-ink-faint">{showTenant ? summary.sampling_key : summary.reward_composition}</p>
    {summary.learning_semantics === "ts1" && <p data-testid="legacy-belief" className="text-xs text-ink-faint">Legacy (ts1) belief: frozen, kept for the record, not sampled by this gateway.</p>}
    <CollectionBrowser collection={c} label={`arms for ${summary.task_type}`} />
    {c.query.isError && <QueryProblem title="Could not load arm details" onRetry={() => void c.query.refetch()} />}
    <p className="text-xs text-ink-soft">{c.query.data?.arm_total??summary.arm_total} arms in this workload. Scores below cover this page; whole-workload convergence is not inferred from a partial page.</p>
    <ul className="space-y-2">{c.visible.map(a => <li key={a.arm} className="flex flex-wrap justify-between gap-2 text-xs"><span className="break-all font-data">{a.arm}</span><span>score {a.mean.toFixed(3)}  |  live observations ≥ {a.live_observations.toFixed(1)}{a.observed_decisions != null ? `  |  observed ${a.observed_decisions}, rated ${a.rated_decisions ?? 0}` : ""}</span></li>)}</ul>
  </section>;
  return (
    <section className="rounded-(--radius-card) border border-hairline bg-ground p-4"
      data-testid={`workload-${workload.task_type}`}>
      {summary.arm_total != null && <CollectionBrowser collection={c} label={`arms for ${summary.task_type}`} />}
      <header className="mb-2 flex items-start justify-between gap-3">
        <div className="flex items-baseline gap-2.5 flex-wrap">
          <span className="text-[14px] font-medium text-ink">{workload.task_type}</span>
          <span className="font-data text-[11px] text-ink-faint">
            {showTenant ? workload.sampling_key : workload.task_type}
          </span>
          {/* Named only when it is NOT the default shape: a posterior trained under a different
              reward composition is a different belief, and reading two of them as one workload is
              the mistake this label exists to prevent. Silent under "additive" so an untouched
              deployment's page is unchanged. */}
          {workload.reward_composition !== "additive" && (
            <span
              className="inline-flex items-center rounded-md border border-hairline px-1.5 py-0.5 font-data text-[10.5px] text-ink-faint"
              title="Reward composition this posterior was trained under. Posteriors trained under different compositions are not comparable."
            >
              reward: {workload.reward_composition}
            </span>
          )}
        </div>
        <span className={cn("inline-flex flex-none items-center rounded-md px-2 py-0.5 text-[11.5px] font-medium", chip.cls)}
          title={conv.separation != null
            ? `The leader sits ${conv.separation.toFixed(1)} combined error bars clear of the runner-up. `
              + "Past 2 the gap is bigger than the uncertainty and reads as converged; past 1 it is "
              + "narrowing; below that the two beliefs still overlap. "
              + "Formally: (μ₁ − μ₂) / √(σ₁² + σ₂²) ≥ 2 converged, ≥ 1 narrowing."
            : "a single arm - nothing to separate from"}>
          {chip.label}
        </span>
      </header>

      {/*
        The sentence comes before the chart, deliberately. A reader who takes one thing from this
        card should take a claim they can act on, not a shape they have to decode first - and every
        word of it is derived from the same alpha and beta the chart is drawn from, so the two can
        never disagree. Ruling E holds in the copy: this says where traffic goes, never that the
        leading model is the best one, which is a counterfactual this data does not hold.
      */}
      <div className="mb-3" data-testid={`reading-${workload.task_type}`}>
        <p className="text-[13.5px] font-medium leading-snug text-ink">{reading.headline}</p>
        <p className="mt-0.5 max-w-[78ch] text-[12.5px] leading-relaxed text-ink-soft">{reading.because}</p>
        {reading.caution && (
          <p className="mt-1 max-w-[78ch] text-[12.5px] leading-relaxed text-[#9a6516]">{reading.caution}</p>
        )}
      </div>

      {showCurves ? (
        <>
          <BetaOverlay arms={workload.arms} label={workload.task_type} />
          <OverlayLegend arms={workload.arms} />
        </>
      ) : (
        <ScoreLine arms={workload.arms} label={workload.task_type} />
      )}

      <button type="button" data-testid={`toggle-curves-${workload.task_type}`}
        onClick={() => setShowCurves((v) => !v)}
        className="mt-2 text-[11.5px] text-primary underline-offset-2 hover:underline">
        {showCurves
          ? "Back to scores with margins"
          : "Show the full distributions instead"}
      </button>
    </section>
  );
}

/** params_version + fetch age — is the learner actually alive? */
function LivenessStrip({ state, loading }: { state: { enabled: boolean; fetched: boolean; version: number | null; age_seconds: number | null; poll_interval_ms: number }; loading: boolean }) {
  // Stale = more than three poll intervals since the last successful fetch.
  const staleAfter = (state.poll_interval_ms / 1000) * 3;
  const stale = state.age_seconds != null && state.age_seconds > staleAfter;
  const live = state.enabled && state.fetched && !stale;

  return (
    <div className="mb-4 flex flex-wrap items-center gap-x-5 gap-y-1.5 rounded-(--radius-control) border border-hairline bg-surface px-3.5 py-2 text-[12px] text-ink-soft">
      <span className="inline-flex items-center gap-2">
        <span aria-hidden className={cn("size-1.5 rounded-full",
          live ? "bg-ok" : state.enabled ? "bg-warn" : "bg-ink-faint")} />
        {!state.enabled ? "bandit routing off"
          : !state.fetched ? (loading ? "loading..." : "never fetched")
          : stale ? "learning stale" : "learning live"}
      </span>
      <span><span className="font-data text-[11px] text-ink-faint">params_version</span>{" "}
        <span className="font-data">{state.version ?? "-"}</span></span>
      <span>last fetched {state.age_seconds != null ? `${formatAge(state.age_seconds)} ago` : "-"}</span>
      <span className="text-ink-faint">polls every {Math.round(state.poll_interval_ms / 1000)}s</span>
    </div>
  );
}

function Panel({ icon, title, children }: { icon: React.ReactNode; title: string; children: React.ReactNode }) {
  return (
    <div className="rounded-(--radius-card) border border-hairline bg-surface px-6 py-14 text-center">
      <div aria-hidden className="flex justify-center text-ink-faint">{icon}</div>
      <h3 className="mt-2.5 text-lg font-semibold text-ink">{title}</h3>
      <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">{children}</p>
    </div>
  );
}

function Note({ icon, tone, children }: { icon: React.ReactNode; tone: "mute" | "violet"; children: React.ReactNode }) {
  return (
    <div className={cn("mt-3 flex items-start gap-2.5 rounded-(--radius-control) px-3.5 py-3 text-[12.5px] leading-relaxed",
      tone === "violet" ? "bg-[#f2f0fb] text-[#4a3a9c]" : "bg-surface text-ink-soft")}>
      <span aria-hidden className="mt-0.5 flex-none opacity-70">{icon}</span>
      <p>{children}</p>
    </div>
  );
}

function formatAge(seconds: number): string {
  if (seconds < 60) return `${Math.round(seconds)}s`;
  if (seconds < 3600) return `${Math.round(seconds / 60)}m`;
  return `${Math.round(seconds / 3600)}h`;
}
