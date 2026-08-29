import { useQuery } from "@tanstack/react-query";
import { Camera, CloudOff, PowerOff, Triangle } from "lucide-react";
import { BetaOverlay, OverlayLegend } from "@/components/observe/BetaOverlay";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import { convergence, type ConvergenceState } from "@/lib/beta";
import { bandit, type ArmBelief, type Workload } from "@/lib/bandit";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import { observations, THIN_EVIDENCE_BELOW } from "@/lib/beta";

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
  single: { label: "one arm", cls: "bg-surface text-ink-soft" },
};

export default function BeliefState() {
  const { me } = useAuth();
  const isOperator = me?.role === "ADMIN";

  const q = useQuery({
    queryKey: ["bandit-state"],
    queryFn: () => bandit.state(),
    refetchInterval: 10_000,        // matches the registry's own poll cadence
  });

  const s = q.data;

  return (
    <div className="mx-auto max-w-[1080px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Belief state</span>
      </div>
      <div className="mb-4 flex items-baseline gap-2.5 flex-wrap">
        <h1 className="text-[23px] font-semibold tracking-tight text-ink">Belief state</h1>
        <span className="font-data text-[12px] text-ink-faint">registry.current() | in-memory</span>
      </div>
      <p className="mb-4 max-w-[68ch] text-[13.5px] leading-relaxed text-ink-soft">
        What the router believes about each model, per workload, learned from how past calls scored.
        Curves that have pulled apart are a settled preference; curves that overlap are still being
        explored - the router keeps sampling them because it cannot yet tell them apart.
        {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
      </p>

      {s && <LivenessStrip state={s} loading={q.isLoading} />}

      <ReadingGuide summary="New to this page? What a curve, a score and a band actually tell you">
        <Term label="The curve">
          is how confident the router is, not how good the model is. A tall narrow curve means many
          outcomes agreeing; a low wide one means the router has barely watched this arm. The curves
          share one vertical scale, so a taller curve really is the more settled belief.
        </Term>
        <Term label="The score">
          next to each arm is the reward the router currently expects from it, between 0 and 1. It
          is a rolling average of how calls to that arm have scored - latency, cost and any quality
          signal, combined by the reward weights. A 0.86 means recent calls to that arm mostly
          scored well. It does not mean the model is 86% correct, and it is not comparable to a
          score from a different workload, which may weigh those signals differently.
        </Term>
        <Term label="The +/- band">
          is the part most worth reading. It is how far the score could move as more outcomes
          arrive. Two arms whose bands overlap are not ranked, however far apart their scores look -
          the gap is inside the noise. Only when the bands pull clear of each other has the router
          actually distinguished them.
        </Term>
        <Term label="Cold start">
          means zero outcomes: the curve on screen is the flat starting assumption every arm is
          seeded with, not something learned. The router has to send traffic to an arm before it can
          believe anything about it, so a new arm always begins here.
        </Term>
        <Term label="Thin evidence">
          flags an arm under {THIN_EVIDENCE_BELOW} outcomes. An arm with nine outcomes has a band
          wide enough to swallow the distance to most of the field, so its position in the ranking
          is close to arbitrary. That is a fact about counting, not a fault in the router - and it
          is the single most common way a page like this gets misread.
        </Term>
        <Term label="Most favored">
          marks the arm with the highest score right now. It is an observation about where traffic
          is going, never a verdict that the arm is the best choice - the router cannot see how the
          arms it did not pick would have done.
        </Term>
        <Term label="If you have read the bandit literature">
          here is the mapping, so nothing on this page is a black box. Each arm carries a Beta
          posterior over its reward rate, written Beta(α, β). The score is the posterior mean
          <span className="font-data"> μ = α/(α+β)</span>; the band is
          <span className="font-data"> ±2σ</span>, where
          <span className="font-data"> σ = √(αβ / ((α+β)²(α+β+1)))</span>; and the outcome count is
          <span className="font-data"> α+β-2</span>, since every arm is seeded at the flat Beta(1,1)
          prior and a prior is not evidence. The router draws one sample per arm from these
          posteriors and takes the highest, which is Thompson sampling. The raw α and β for any arm
          are in its tooltip.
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
      ) : s && s.workloads.length === 0 ? (
        <Panel icon={<CloudOff className="size-5" />} title="No bandit-routed workloads yet">
          The router is learning, but nothing in {isOperator ? "any organization" : "your organization"} has
          been routed by a bandit strategy yet - so there are no workloads to believe anything about.
          Switch a route to a bandit strategy to populate this.
        </Panel>
      ) : (
        <div className="space-y-3">
          {s?.workloads.map((w) => <WorkloadCard key={w.sampling_key} workload={w} showTenant={isOperator} />)}
        </div>
      )}

      {/* The honest ceiling — stated, not worked around with an invented chart. */}
      {s?.fetched && s.workloads.length > 0 && (
        <Note icon={<Camera className="size-4" />} tone="mute">
          This is the belief <em>right now</em> - a single snapshot from the in-memory registry, not a
          history. How each curve got here isn't stored; charting the trajectory over time would need
          new time-series capture.
        </Note>
      )}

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

function WorkloadCard({ workload, showTenant }: { workload: Workload; showTenant: boolean }) {
  const conv = convergence(workload.arms);
  const chip = STATE_CHIP[conv.state];
  return (
    <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
      <header className="mb-1 flex items-start justify-between gap-3">
        <div className="flex items-baseline gap-2.5 flex-wrap">
          <span className="text-[14px] font-medium text-ink">{workload.task_type}</span>
          <span className="font-data text-[11px] text-ink-faint">
            {showTenant ? workload.sampling_key : workload.task_type}
          </span>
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
      <BetaOverlay arms={workload.arms} label={workload.task_type} />
      <OverlayLegend arms={workload.arms} />
      <EvidenceLine arms={workload.arms} state={conv.state} />
    </section>
  );
}

/**
 * The workload's evidence in one line, stated before a reader can misread the ranking above.
 *
 * <p>The chip on the card header says converged / narrowing / exploring, which is a claim about
 * SEPARATION. This says what that claim rests on. A workload can read "converged" off two arms with
 * eleven outcomes between them, and an operator who sees only the chip will act on a ranking that
 * the next fifty calls could reverse. The separation measure is already uncertainty-aware, so it
 * will not call that converged - but the honest thing is to show the count, not to rely on a reader
 * trusting a measure they cannot see.
 */
function EvidenceLine({ arms, state }: { arms: ArmBelief[]; state: ConvergenceState }) {
  const total = arms.reduce((sum, a) => sum + observations(a.alpha, a.beta), 0);
  const cold = arms.filter((a) => observations(a.alpha, a.beta) === 0).length;
  const thin = total < THIN_EVIDENCE_BELOW;
  return (
    <p className="mt-2 text-[11.5px] leading-relaxed text-ink-faint">
      {total === 0
        ? <>No outcomes recorded yet across {arms.length} arm{arms.length === 1 ? "" : "s"} - every curve
            here is the starting assumption, not something learned.</>
        : <>{total} outcome{total === 1 ? "" : "s"} across {arms.length} arm{arms.length === 1 ? "" : "s"}
            {cold > 0 && <>, {cold} of which {cold === 1 ? "has" : "have"} never been tried</>}.
            {thin && <span className="text-[#9a6516]"> That is thin enough that the ranking above can still
              reorder; treat it as early, not settled.</span>}
            {!thin && state === "exploring" && <> The router is still sampling these arms because their
              bands overlap, not because anything is wrong.</>}</>}
    </p>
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
