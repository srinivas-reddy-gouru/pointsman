import { useMemo, useState } from "react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import {
  Area, AreaChart, CartesianGrid, Line, LineChart, ReferenceArea, ResponsiveContainer, XAxis, YAxis,
} from "recharts";
import { AlertTriangle, CircleDot, CircleSlash, Hourglass, Info } from "lucide-react";
import { Banner } from "@/components/observe/banners";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import { ChartBoundary } from "@/components/ErrorBoundary";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import {
  convergence, isSettling, shareConvergence, shareEntropy,
  CONVERGED_BELOW, NARROWING_DROP, SETTLING_ABOVE,
  type ConvergenceBucket, type ShareConvergence,
} from "@/lib/convergence";

/**
 * Observe › Convergence (P6c) — the time view: how the router's choices and outcomes evolve per
 * workload. P6a is the per-decision history, P6b the belief this instant; here "it's learning"
 * becomes a trend — share-of-traffic per arm over buckets (convergence reads as one band widening),
 * settled-only mean reward with the settling tail made visible, and the explore/exploit mix.
 * Reads {@code GET /admin/ops/convergence}; DISPLAY-ONLY, on-demand (probe-proven, no rollup).
 * Algorithm-agnostic: Thompson and LinTS rows aggregate identically — no LinTS special-casing.
 *
 * NO REGRET anywhere (Ruling E): share-shift is an observation, not a verdict. The page says which
 * arm the router increasingly favors, never that it chose the best one.
 */

const RANGES: [number, string][] = [[1, "24 hours"], [7, "7 days"], [12, "12 days"], [30, "30 days"]];

/** Stable per-arm hues — the same ramp as P6b's overlay, so an arm keeps its color across screens. */
const RAMP = ["#2563c9", "#7c4dcc", "#0e8060", "#c2571f", "#3565f0", "#a1791f"];
const MIX_COLOR = { exploit: "#3565f0", explore: "#b26b00", cold_start: "#9aa1ac" } as const;

const STATE_CHIP: Record<ShareConvergence, { label: string; cls: string }> = {
  converged: { label: "converged", cls: "bg-ok/12 text-[#0c7a5c]" },
  narrowing: { label: "narrowing", cls: "bg-primary-wash text-primary-deep" },
  exploring: { label: "still exploring", cls: "bg-warn/12 text-[#9a6516]" },
};

export default function Convergence() {
  const { me } = useAuth();
  const isOperator = me?.role === "ADMIN";
  const [days, setDays] = useState(12);

  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["convergence", { days }],
    queryFn: () => convergence.get(days),
    placeholderData: keepPreviousData,
  });

  const data = q.data;
  const workloads = useMemo(() => groupWorkloads(data?.items ?? []), [data]);
  const empty = !q.isLoading && (data?.items.length ?? 0) === 0;

  return (
    <div className="mx-auto max-w-[860px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Convergence</span>
      </div>
      <div className="mb-1 flex items-baseline gap-2.5 flex-wrap">
        <h1 className="text-[23px] font-semibold tracking-tight text-ink">Convergence</h1>
        <span className="font-data text-[12px] text-ink-faint">GET /admin/ops/convergence</span>
      </div>
      <p className="mb-3 max-w-[68ch] text-[13.5px] leading-relaxed text-ink-soft">
        How routing evolves per workload - which arm the router increasingly favors, and how the
        outcomes score along the way.
        {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
      </p>

      {/* range + server-computed granularity */}
      <div className="mb-3 flex flex-wrap items-center gap-2">
        <div className="flex flex-wrap gap-1.5">
          {RANGES.map(([d, label]) => (
            <button key={d} onClick={() => setDays(d)}
              className={cn("rounded-full border px-2.5 py-1 text-[12px] font-medium transition-colors",
                days === d ? "border-transparent bg-primary text-white"
                  : "border-hairline bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
              {label}
            </button>
          ))}
        </div>
        {data && (
          <span className="rounded-lg bg-surface px-2.5 py-1 text-[12px] text-ink-soft">
            {data.granularity === "hour" ? "hourly" : "daily"} buckets
          </span>
        )}
        <span className="text-[12px] text-ink-faint">granularity server-computed from the range</span>
      </div>

      {data && !empty && (
        <Disclosures sampleRate={data.disclosures.sample_rate} dropped={data.disclosures.dropped_total} />
      )}

      <ReadingGuide summary="New to this page? What share, entropy and the shaded tail mean">
        <Term label="Share of traffic">
          is the top chart: what fraction of this workload's calls each arm served in each bucket. A
          single band widening until it fills the chart is what learning looks like here. It is a
          record of where traffic went, not a scorecard.
        </Term>
        <Term label="Share entropy">
          compresses that chart to one number so two workloads can be compared. 1.0 means traffic
          split evenly across the arms - the router has no preference yet. 0 means one arm is taking
          everything. A number falling over time is the router making up its mind; a number sitting
          still is a router that has not yet found a difference worth acting on.
        </Term>
        <Term label="Mean reward">
          is the second chart: how the calls each arm served actually scored, between 0 and 1. Only
          decisions whose outcome has landed are counted, which is why it can lag the share chart.
        </Term>
        <Term label="The shaded tail">
          marks recent buckets where most rewards have not arrived yet. Those means rest on a handful
          of settled calls, so they are drawn dashed and will move. Reading a trend into the dashed
          section is reading noise.
        </Term>
        <Term label="If you want the formula">
          traffic spread is normalised Shannon entropy over the per-arm share:
          <span className="font-data"> H = −Σ pᵢ log pᵢ / log k</span> for k arms, so it lands on
          [0,1] whatever the arm count and two workloads with different numbers of arms stay
          comparable. 1.0 is the uniform split; 0 is all traffic on one arm.
        </Term>
        <Term label="Explore, exploit, cold start">
          in the mix chart are the three reasons a decision was made: exploit took the arm the router
          currently favors, explore deliberately sampled another to keep learning, and cold start had
          no belief to act on yet. A healthy learner never drops explore to zero - that is how it
          notices an arm that has quietly degraded.
        </Term>
      </ReadingGuide>

      {/* the no-regret framing — an observation, never a verdict (Ruling E) */}
      <div className="mb-3 flex items-start gap-2.5 rounded-(--radius-control) bg-surface px-3.5 py-3 text-[12.5px] leading-relaxed text-ink-soft">
        <Info aria-hidden className="mt-0.5 size-4 flex-none opacity-70" />
        <p>
          Convergence here is <em>share-shift</em> - the router routing an arm more and more for a
          workload. That is an observation, not a verdict: it says which arm the router increasingly
          favors, not which arm is objectively best. No regret is shown, because that would need a
          counterfactual this data doesn't hold.
        </p>
      </div>

      {empty ? (
        <EmptyState isOperator={isOperator} />
      ) : (
        <>
          {workloads.map((w) => <WorkloadCard key={w.taskType} w={w} granularity={data?.granularity ?? "day"} />)}
          {workloads.length > 0 && <MixCard items={data?.items ?? []} granularity={data?.granularity ?? "day"} />}
        </>
      )}
    </div>
  );
}

// ── data shaping ─────────────────────────────────────────────────────────────────────

interface Workload {
  taskType: string;
  arms: string[];                       // ranked by total decisions, desc
  buckets: string[];                    // sorted asc
  shareRows: Record<string, unknown>[];  // {t, [arm]: decisions}
  rewardRows: Record<string, unknown>[]; // {t, [arm]: solid mean, [arm#tail]: settling mean}
  settlingFrom: number;                 // index of the first bucket in the trailing settling run; = buckets.length if none
  entropyFirst: number;
  entropyLast: number;
  finalShare: Record<string, number>;
  state: ShareConvergence;
}

function groupWorkloads(items: ConvergenceBucket[]): Workload[] {
  const byTask = new Map<string, ConvergenceBucket[]>();
  for (const it of items) {
    const key = it.task_type ?? "-";
    (byTask.get(key) ?? byTask.set(key, []).get(key)!).push(it);
  }

  return [...byTask.entries()].map(([taskType, rows]) => {
    const buckets = [...new Set(rows.map((r) => r.bucket))].sort();
    const armTotals = new Map<string, number>();
    for (const r of rows) armTotals.set(r.arm, (armTotals.get(r.arm) ?? 0) + r.decisions);
    const arms = [...armTotals.keys()].sort((a, b) => (armTotals.get(b) ?? 0) - (armTotals.get(a) ?? 0));

    const cell = new Map<string, ConvergenceBucket>();
    for (const r of rows) cell.set(`${r.bucket}|${r.arm}`, r);

    // bucket-level settling: pending share across the whole workload-bucket above the threshold
    const settling = buckets.map((b) => {
      let pending = 0, decisions = 0;
      for (const a of arms) {
        const c = cell.get(`${b}|${a}`);
        if (c) { pending += c.pending; decisions += c.decisions; }
      }
      return isSettling(pending, decisions);
    });
    // the TRAILING contiguous settling run (the prototype's shaded tail)
    let settlingFrom = buckets.length;
    for (let i = buckets.length - 1; i >= 0 && settling[i]; i--) settlingFrom = i;

    const shareRows = buckets.map((b) => {
      const row: Record<string, unknown> = { t: b };
      for (const a of arms) row[a] = cell.get(`${b}|${a}`)?.decisions ?? 0;
      return row;
    });

    const rewardRows = buckets.map((b, i) => {
      const row: Record<string, unknown> = { t: b };
      for (const a of arms) {
        const mean = cell.get(`${b}|${a}`)?.mean_reward ?? null;
        // solid up to (and including) the settling boundary; dashed tail from the boundary on —
        // the boundary point lives in both so the line stays continuous.
        row[a] = i <= settlingFrom ? mean : null;
        row[`${a}#tail`] = i >= settlingFrom ? mean : null;
      }
      return row;
    });

    const sharesAt = (i: number) => {
      const total = arms.reduce((s, a) => s + (cell.get(`${buckets[i]}|${a}`)?.decisions ?? 0), 0);
      return arms.map((a) => (total > 0 ? (cell.get(`${buckets[i]}|${a}`)?.decisions ?? 0) / total : 0));
    };
    const entropyFirst = buckets.length ? shareEntropy(sharesAt(0)) : 0;
    const entropyLast = buckets.length ? shareEntropy(sharesAt(buckets.length - 1)) : 0;
    const lastShares = buckets.length ? sharesAt(buckets.length - 1) : [];
    const finalShare = Object.fromEntries(arms.map((a, i) => [a, lastShares[i] ?? 0]));

    return {
      taskType, arms, buckets, shareRows, rewardRows, settlingFrom,
      entropyFirst, entropyLast, finalShare,
      state: shareConvergence(entropyFirst, entropyLast),
    };
  }).sort((a, b) => a.taskType.localeCompare(b.taskType));
}

// ── the cards ────────────────────────────────────────────────────────────────────────

function WorkloadCard({ w, granularity }: { w: Workload; granularity: "hour" | "day" }) {
  const chip = STATE_CHIP[w.state];
  const color = (arm: string) => RAMP[w.arms.indexOf(arm) % RAMP.length];
  const fmt = (t: string) => label(t, granularity);
  const hasSettlingTail = w.settlingFrom < w.buckets.length;

  return (
    <section className="mt-3 rounded-(--radius-card) border border-hairline bg-ground p-4">
      <header className="mb-1 flex items-start justify-between gap-3">
        <span className="text-[14px] font-medium text-ink">{w.taskType}</span>
        <span className={cn("inline-flex flex-none items-center rounded-md px-2 py-0.5 text-[11.5px] font-medium", chip.cls)}
          title={`traffic spread ${w.entropyFirst.toFixed(2)} then ${w.entropyLast.toFixed(2)}; converged below ${CONVERGED_BELOW}, narrowing on a fall ≥ ${NARROWING_DROP}`}>
          {chip.label}
        </span>
      </header>

      <div className="mb-0.5 text-[11px] tracking-[0.02em] text-ink-faint">
        share of traffic over time - convergence reads as one band widening
      </div>
      <ChartBoundary height={170}>
      <ResponsiveContainer width="100%" height={170}>
        <AreaChart data={w.shareRows} stackOffset="expand" margin={{ top: 6, right: 6, left: 0, bottom: 0 }}>
          <CartesianGrid stroke="#eef0f4" vertical={false} />
          <XAxis dataKey="t" tickFormatter={fmt} tick={{ fontSize: 10, fill: "#8f93a3" }}
            axisLine={false} tickLine={false} minTickGap={28} />
          <YAxis tickFormatter={(v: number) => `${Math.round(v * 100)}%`} ticks={[0, 0.5, 1]}
            tick={{ fontSize: 10, fill: "#8f93a3" }} axisLine={false} tickLine={false} width={34} />
          {w.arms.map((a) => (
            <Area key={a} dataKey={a} stackId="share" stroke="#ffffff" strokeWidth={1}
              fill={color(a)} fillOpacity={0.9} isAnimationActive={false} />
          ))}
        </AreaChart>
      </ResponsiveContainer>
      </ChartBoundary>
      <div className="mt-1.5 flex flex-wrap gap-x-4 gap-y-1">
        {w.arms.map((a) => (
          <span key={a} className="inline-flex items-center gap-1.5 text-[12px]">
            <span aria-hidden className="size-3 rounded-[3px]" style={{ background: color(a) }} />
            <span className="font-data text-ink-soft">{a}</span>
            <span className="font-data text-ink-faint">{Math.round((w.finalShare[a] ?? 0) * 100)}%</span>
          </span>
        ))}
      </div>
      <div className="mt-1 text-[11px] text-ink-faint">
        traffic spread {w.entropyFirst.toFixed(2)} then {w.entropyLast.toFixed(2)}
        {" "}(1.0 = split evenly across arms, 0 = one arm takes everything)
      </div>

      <div className="mt-3.5 mb-0.5 text-[11px] tracking-[0.02em] text-ink-faint">
        mean reward per arm - settled decisions only
      </div>
      <ChartBoundary height={130}>
      <ResponsiveContainer width="100%" height={130}>
        <LineChart data={w.rewardRows} margin={{ top: 6, right: 6, left: 0, bottom: 0 }}>
          <CartesianGrid stroke="#eef0f4" vertical={false} />
          <XAxis dataKey="t" tickFormatter={fmt} tick={{ fontSize: 10, fill: "#8f93a3" }}
            axisLine={false} tickLine={false} minTickGap={28} />
          <YAxis domain={[0, 1]} ticks={[0, 0.5, 1]} tick={{ fontSize: 10, fill: "#8f93a3" }}
            axisLine={false} tickLine={false} width={34} />
          {hasSettlingTail && (
            <ReferenceArea x1={w.buckets[w.settlingFrom]} x2={w.buckets[w.buckets.length - 1]}
              fill="#f5f6f8" fillOpacity={0.7} />
          )}
          {w.arms.map((a) => (
            <Line key={a} dataKey={a} stroke={color(a)} strokeWidth={1.8} dot={false}
              isAnimationActive={false} connectNulls={false} />
          ))}
          {w.arms.map((a) => (
            <Line key={`${a}#tail`} dataKey={`${a}#tail`} stroke={color(a)} strokeWidth={1.8}
              strokeDasharray="3 3" strokeOpacity={0.55} isAnimationActive={false}
              dot={{ r: 2.4, fill: "#ffffff", strokeWidth: 1.2 }} connectNulls={false} />
          ))}
        </LineChart>
      </ResponsiveContainer>
      </ChartBoundary>
      {hasSettlingTail && (
        <div className="mt-1 flex items-start gap-1.5 text-[11px] leading-relaxed text-ink-faint">
          <span aria-hidden>|</span>
          <span>
            shaded tail = recent buckets still settling: more than {Math.round(SETTLING_ABOVE * 100)}%
            of rewards are pending (<span className="font-data">reward_at IS NULL</span>), so those
            means sit on a small denominator and are drawn dashed, never as if final
          </span>
        </div>
      )}
    </section>
  );
}

/** Explore vs exploit — the provenance mix across all workloads, per bucket. */
function MixCard({ items, granularity }: { items: ConvergenceBucket[]; granularity: "hour" | "day" }) {
  const rows = useMemo(() => {
    const byBucket = new Map<string, { exploit: number; explore: number; cold_start: number }>();
    for (const it of items) {
      const agg = byBucket.get(it.bucket) ?? { exploit: 0, explore: 0, cold_start: 0 };
      agg.exploit += it.exploit; agg.explore += it.explore; agg.cold_start += it.cold_start;
      byBucket.set(it.bucket, agg);
    }
    return [...byBucket.entries()].sort(([a], [b]) => a.localeCompare(b))
      .map(([t, v]) => ({ t, ...v }));
  }, [items]);

  return (
    <section className="mt-3 rounded-(--radius-card) border border-hairline bg-ground p-4">
      <header className="mb-1 flex items-baseline gap-2.5">
        <span className="text-[14px] font-medium text-ink">Explore vs exploit</span>
        <span className="font-data text-[11px] text-ink-faint">all workloads</span>
      </header>
      <div className="mb-0.5 text-[11px] tracking-[0.02em] text-ink-faint">
        share of decisions by provenance, over time
      </div>
      <ChartBoundary height={150}>
      <ResponsiveContainer width="100%" height={150}>
        <AreaChart data={rows} stackOffset="expand" margin={{ top: 6, right: 6, left: 0, bottom: 0 }}>
          <CartesianGrid stroke="#eef0f4" vertical={false} />
          <XAxis dataKey="t" tickFormatter={(t: string) => label(t, granularity)}
            tick={{ fontSize: 10, fill: "#8f93a3" }} axisLine={false} tickLine={false} minTickGap={28} />
          <YAxis tickFormatter={(v: number) => `${Math.round(v * 100)}%`} ticks={[0, 0.5, 1]}
            tick={{ fontSize: 10, fill: "#8f93a3" }} axisLine={false} tickLine={false} width={34} />
          {(["exploit", "explore", "cold_start"] as const).map((k) => (
            <Area key={k} dataKey={k} stackId="mix" stroke="#ffffff" strokeWidth={1}
              fill={MIX_COLOR[k]} fillOpacity={0.9} isAnimationActive={false} />
          ))}
        </AreaChart>
      </ResponsiveContainer>
      </ChartBoundary>
      <div className="mt-1.5 flex flex-wrap gap-x-4 gap-y-1 text-[12px]">
        <LegendSwatch color={MIX_COLOR.exploit} label="exploit (posterior)" />
        <LegendSwatch color={MIX_COLOR.explore} label="explore (exploration floor)" />
        <LegendSwatch color={MIX_COLOR.cold_start} label="cold-start (uniform prior)" />
      </div>
    </section>
  );
}

function LegendSwatch({ color, label: text }: { color: string; label: string }) {
  return (
    <span className="inline-flex items-center gap-1.5">
      <span aria-hidden className="size-3 rounded-[3px]" style={{ background: color }} />
      <span className="text-ink-soft">{text}</span>
    </span>
  );
}

/** The honesty banners — P6a's vocabulary, with shares called out as estimates under sampling. */
function Disclosures({ sampleRate, dropped }: { sampleRate: number; dropped: number }) {
  const sampled = sampleRate < 1;
  return (
    <div className="mb-3 flex flex-wrap gap-2">
      {sampled && (
        <Banner tone="warn" icon={<CircleDot className="size-3.5" />}>
          {Math.round(sampleRate * 100)}% sample | shares and counts are estimates
        </Banner>
      )}
      {dropped > 0 && (
        <Banner tone="danger" icon={<AlertTriangle className="size-3.5" />}>
          {dropped.toLocaleString()} decision{dropped === 1 ? "" : "s"} dropped since boot (queue overflow)
        </Banner>
      )}
      <Banner tone="mute" icon={<Hourglass className="size-3.5" />}>
        orphan rewards discarded by design
      </Banner>
    </div>
  );
}

/** The designed static-strategy empty state — never a blank chart (Ruling A). */
function EmptyState({ isOperator }: { isOperator: boolean }) {
  return (
    <div className="rounded-(--radius-card) border border-hairline bg-surface px-6 py-16 text-center">
      <CircleSlash aria-hidden className="mx-auto size-5 text-ink-faint" />
      <h3 className="mt-2 text-lg font-semibold text-ink">Nothing to converge on yet</h3>
      <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">
        {isOperator
          ? "No bandit-routed decisions have been logged, so there is nothing to chart. This view covers learning-routed traffic - switch a route to a bandit strategy to populate it."
          : "Your traffic uses a static strategy, so there are no bandit-routed decisions to chart. This view covers learning-routed traffic - switch a route to a bandit strategy to populate it."}
      </p>
    </div>
  );
}

function label(iso: string, granularity: "hour" | "day"): string {
  const d = new Date(iso);
  return granularity === "hour"
    ? d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
    : d.toLocaleDateString([], { month: "short", day: "numeric" });
}
