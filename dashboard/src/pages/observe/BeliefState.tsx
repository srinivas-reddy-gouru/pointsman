import { useQuery } from "@tanstack/react-query";
import { Camera, CloudOff, PowerOff, Triangle } from "lucide-react";
import { BetaOverlay, OverlayLegend } from "@/components/observe/BetaOverlay";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import { convergence, type ConvergenceState } from "@/lib/beta";
import { bandit, type Workload } from "@/lib/bandit";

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
        Observe <span aria-hidden>›</span> <span className="font-medium text-ink">Belief state</span>
      </div>
      <div className="mb-4 flex items-baseline gap-2.5 flex-wrap">
        <h1 className="text-[23px] font-semibold tracking-tight text-ink">Belief state</h1>
        <span className="font-data text-[12px] text-ink-faint">registry.current() · in-memory</span>
      </div>
      <p className="mb-4 max-w-[68ch] text-[13.5px] leading-relaxed text-ink-soft">
        What the router believes about each model, per workload. Curves that have pulled apart are a
        settled preference; curves that overlap are still being explored.
        {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
      </p>

      {s && <LivenessStrip state={s} loading={q.isLoading} />}

      {/* The three distinct truths, never collapsed into one "empty". */}
      {s && !s.enabled ? (
        <Panel icon={<PowerOff className="size-5" />} title="Bandit routing is switched off">
          No learner is running, so there is no belief to show. Traffic is routed by the static
          strategies instead. This is a configuration state — not a learner that failed to report.
        </Panel>
      ) : s && !s.fetched ? (
        <Panel icon={<CloudOff className="size-5" />} title="Learning hasn’t arrived yet">
          The parameters registry is empty — <span className="font-data text-[12px]">current()</span> is
          null until the first successful poll of the policy service. No belief has been fetched, so
          there is nothing to draw. This is distinct from every arm sitting at a flat prior.
        </Panel>
      ) : s && s.workloads.length === 0 ? (
        <Panel icon={<CloudOff className="size-5" />} title="No bandit-routed workloads yet">
          The router is learning, but nothing in {isOperator ? "any organization" : "your organization"} has
          been routed by a bandit strategy yet — so there are no workloads to believe anything about.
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
          This is the belief <em>right now</em> — a single snapshot from the in-memory registry, not a
          history. How each curve got here isn’t stored; charting the trajectory over time would need
          new time-series capture.
        </Note>
      )}

      {/* Ruling H — LinTS is disclosed, never drawn as Beta. */}
      {!!s?.lints_key_count && s.lints_key_count > 0 && (
        <Note icon={<Triangle className="size-4" />} tone="violet">
          {s.lints_key_count} sampling key{s.lints_key_count === 1 ? "" : "s"} route via LinTS
          (contextual). Their state isn’t a single Beta per arm — it’s a linear model per arm — so it
          renders differently and isn’t shown in this Beta view.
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
            ? `leader vs. runner-up separation ${conv.separation.toFixed(1)}σ (≥2 converged, ≥1 narrowing)`
            : "a single arm — nothing to separate from"}>
          {chip.label}
        </span>
      </header>
      <BetaOverlay arms={workload.arms} label={workload.task_type} />
      <OverlayLegend arms={workload.arms} />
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
          : !state.fetched ? (loading ? "loading…" : "never fetched")
          : stale ? "learning stale" : "learning live"}
      </span>
      <span><span className="font-data text-[11px] text-ink-faint">params_version</span>{" "}
        <span className="font-data">{state.version ?? "—"}</span></span>
      <span>last fetched {state.age_seconds != null ? `${formatAge(state.age_seconds)} ago` : "—"}</span>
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
