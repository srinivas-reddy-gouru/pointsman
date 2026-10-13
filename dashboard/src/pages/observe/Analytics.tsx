import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useId, useMemo, useState } from "react";
import { usePersistedState, ORG_KEY, WINDOW_KEY } from "@/lib/usePersistedState";
import { useQuery } from "@tanstack/react-query";
import { ChartBoundary } from "@/components/ErrorBoundary";
import {
  Area, AreaChart, Bar, BarChart, CartesianGrid, Cell, ComposedChart, Pie, PieChart,
  ResponsiveContainer, Tooltip, XAxis, YAxis,
} from "recharts";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { useAuth } from "@/auth/AuthContext";
import { analytics, type AnalyticsPoint, type AnalyticsWindow, type GroupRow } from "@/lib/observe";
import {
  chipFor, compactMs, compactNumber, compactUsd, fullNumber, fullUsd, ms, msParts,
} from "@/lib/format";
import { orgs } from "@/lib/orgs";
import { keys } from "@/lib/keys";
import { models } from "@/lib/registry";
import { cn } from "@/lib/utils";
import { TrendingDown, TrendingUp } from "lucide-react";

/**
 * Observe → Analytics — matched to the approved reference prototype
 * (design-prototypes/analytics-overview.html; where words and pixels disagree, the
 * prototype wins). Ledger-backed, org-scoped, honest:
 *
 *  · ONE KPI anatomy × 5: eyebrow · big mono number · delta CHIP · bottom sparkline.
 *  · Chips run the noise-suppression table (lib/format.chipFor): empty prior → nothing,
 *    tiny prior → "new traffic window" (never a bare huge %), |Δ|<1% → "— steady".
 *  · The differentiator strip: one quiet sentence, every number ledger-derived and
 *    org-scoped; the cache payback carries its "est." label inline.
 *  · Latency = a p50/p95 band; NULL buckets stay gaps. Tokens = stacked IN/OUT bars.
 *  · Status metrics may use status tones for their stroke (DESIGN.md ruling) —
 *    the success sparkline is ok-green; every other data stroke is the one blue.
 *    Aurora never as data.
 */

const BLUE = "var(--color-primary)";
const BLUE_DEEP = "var(--color-primary-deep)";
const BLUE_SOFT = "var(--color-blue-soft)";
const INK_SOFT = "#5a5e6e";
const INK_FAINT = "var(--color-ink-faint)";
const HAIRLINE = "#e9ebf0";
const DANGER = "var(--color-danger)";
const OK = "var(--color-ok)";
const P50_GRAY = "#c6cad6";
/** donut slices: the one blue + neutral inks, darkest-to-lightest (never aurora). */
const SLICES = [BLUE, "#5a5e6e", "#8f93a3", "#b8bcc9", "#d9dce4"];

type Tab = "overview" | "models" | "cache" | "errors";

export default function Analytics() {
  const { me } = useAuth();
  const orgList = useQuery({ queryKey: ["orgs"], queryFn: orgs.list, enabled: me?.orgId == null });
  const [pickedOrg, setPickedOrg] = usePersistedState<string | null>(ORG_KEY, null);
  const orgId = me?.orgId ?? pickedOrg ?? (orgList.data && orgList.data[0]?.id) ?? null;

  const [tab, setTab] = useState<Tab>("overview");
  const [window, setWindow] = usePersistedState<AnalyticsWindow>(WINDOW_KEY, "24h");

  return (
    <div>
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <PageTitle page="analytics" className="text-2xl font-semibold tracking-tight text-ink">Analytics</PageTitle>
          <p className="mt-1 text-sm text-ink-soft">Your organization's traffic, from the usage ledger - no external backend required.</p>
        </div>
        <div className="flex flex-wrap items-end gap-3">
          {me?.orgId == null && (orgList.data?.length ?? 0) > 1 && (
            <div className="w-48">
              <Label htmlFor="an-org" className="sr-only">Organization</Label>
              <Select value={orgId ?? undefined} onValueChange={setPickedOrg}>
                <SelectTrigger id="an-org"><SelectValue placeholder="Organization" /></SelectTrigger>
                <SelectContent>
                  {(orgList.data ?? []).map((o) => <SelectItem key={o.id} value={o.id}>{o.name}</SelectItem>)}
                </SelectContent>
              </Select>
            </div>
          )}
          <div className="w-28">
            <Label htmlFor="an-window" className="sr-only">Window</Label>
            <Select value={window} onValueChange={(v) => setWindow(v as AnalyticsWindow)}>
              <SelectTrigger id="an-window"><SelectValue /></SelectTrigger>
              <SelectContent>
                <SelectItem value="24h">24 hours</SelectItem>
                <SelectItem value="7d">7 days</SelectItem>
                <SelectItem value="30d">30 days</SelectItem>
              </SelectContent>
            </Select>
          </div>
        </div>
      </div>

      <div role="tablist" className="mt-5 flex gap-1 border-b border-hairline">
        {(["overview", "models", "cache", "errors"] as Tab[]).map((t) => (
          <button key={t} role="tab" aria-selected={tab === t} onClick={() => setTab(t)}
            className={cn(
              "rounded-t-(--radius-control) px-4 py-2 text-sm font-medium transition-colors duration-(--duration-fast) ease-(--ease-out)",
              tab === t ? "border-b-2 border-primary text-primary-deep" : "text-ink-soft hover:text-ink")}>
            {t[0].toUpperCase() + t.slice(1)}
          </button>
        ))}
      </div>

      {orgList.isError && <QueryProblem title="Could not load organizations" onRetry={() => void orgList.refetch()} />}
      {!orgId ? (orgList.isLoading ? <QueryLoading label="Loading organizations..." /> : !orgList.isError &&
        <p role="status" className="mt-6 text-sm text-ink-soft">No organization is available yet. Set up an organization to view its traffic.</p>) : (
        <div key={tab} className="animate-page-in mt-6">
          {tab === "overview" && <OverviewTab orgId={orgId} window={window} />}
          {tab === "models" && <ModelsTab orgId={orgId} window={window} />}
          {tab === "cache" && <CacheTab orgId={orgId} window={window} />}
          {tab === "errors" && <ErrorsTab orgId={orgId} window={window} />}
        </div>
      )}
    </div>
  );
}

function Empty({ text }: { text: string }) {
  return (
    <div data-testid="analytics-empty"
      className="rounded-(--radius-card) border border-hairline bg-surface/50 p-10 text-center text-sm text-ink-soft">
      {text}
    </div>
  );
}

/* ── hand-SVG sparklines (pixel control the prototype demands) ────────────── */

function sparkPath(vals: number[], w: number, h: number): string {
  const pad = 2;
  const min = Math.min(...vals);
  const max = Math.max(...vals);
  const span = max - min || 1;
  const xs = vals.map((_, i) => pad + (i * (w - 2 * pad)) / (vals.length - 1));
  const ys = vals.map((v) => h - pad - ((v - min) / span) * (h - 2 * pad));
  let d = `M${xs[0]},${ys[0]}`;
  for (let i = 1; i < vals.length; i++) {
    const xc = (xs[i - 1] + xs[i]) / 2;
    const yc = (ys[i - 1] + ys[i]) / 2;
    d += ` Q${xs[i - 1]},${ys[i - 1]} ${xc.toFixed(1)},${yc.toFixed(1)}`;
  }
  d += ` L${xs[xs.length - 1]},${ys[ys.length - 1]}`;
  return d;
}

function HandSpark({ values, w = 220, h = 30, stroke = BLUE, fill = false, className }: {
  values: number[]; w?: number; h?: number; stroke?: string; fill?: boolean; className?: string;
}) {
  // useId, not Math.random: this is React's own API for a unique DOM id, and it is stable across
  // re-renders. The random version was an impure call during render - the id could change under a
  // re-render and orphan the gradient the fill references. BetaCurve already does it this way.
  const gid = useId();
  if (values.length < 2) return <div style={{ height: h }} />;   // one bucket isn't a trend
  const d = sparkPath(values, w, h);
  return (
    <svg viewBox={`0 0 ${w} ${h}`} preserveAspectRatio="none" aria-hidden
      className={cn("block w-full", className)} style={{ height: h }}>
      {fill && (
        <defs>
          <linearGradient id={gid} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0" stopColor="#3565f0" stopOpacity="0.18" />
            <stop offset="1" stopColor="#3565f0" stopOpacity="0" />
          </linearGradient>
        </defs>
      )}
      {fill && <path d={`${d} L${w - 2},${h} L2,${h} Z`} fill={`url(#${gid})`} />}
      <path d={d} fill="none" stroke={stroke} strokeWidth="1.8" vectorEffect="non-scaling-stroke" />
    </svg>
  );
}

/* ── the delta CHIP (the prototype's pill + the noise-suppression table) ──── */

/** How an INCREASE reads for this metric (Phase-0 ruled, prototype-confirmed). */
type Direction = "up-good" | "up-bad";

function chipTone(direction: Direction, pct: number): string {
  const up = pct > 0;
  const good = direction === "up-good" ? up : !up;
  return good ? "bg-ok/10 text-[#0c8a67]" : "bg-danger/10 text-[#c4373d]";
}

function DeltaChip({ current, prior, priorRequests, direction, windowLabel }: {
  current: number; prior: number | null | undefined;
  priorRequests: number | null | undefined; direction: Direction; windowLabel: string;
}) {
  const c = chipFor(current, prior, priorRequests);
  if (c.kind === "none") return null;   // empty prior window — honest absence
  if (c.kind === "new") {
    return (
      <span data-testid="delta-chip" data-tone="flat"
        className="inline-flex items-center gap-1 rounded-full bg-surface px-2 py-0.5 text-[11.5px] font-medium text-ink-soft">
        new traffic window
      </span>
    );
  }
  if (c.kind === "steady") {
    return (
      <span data-testid="delta-chip" data-tone="flat"
        className="inline-flex items-center gap-1 rounded-full bg-surface px-2 py-0.5 text-[11.5px] font-medium text-ink-soft">
        - steady
      </span>
    );
  }
  const tone = chipTone(direction, c.pct);
  return (
    <span data-testid="delta-chip" data-tone={tone}
      className={cn("inline-flex items-center gap-1 rounded-full px-2 py-0.5 font-data text-[11.5px] font-medium", tone)}>
      {c.pct > 0 ? <TrendingUp aria-hidden className="inline size-3" />
                 : <TrendingDown aria-hidden className="inline size-3" />}{" "}{Math.abs(c.pct) >= 100 ? Math.round(Math.abs(c.pct)) : Math.abs(c.pct).toFixed(1)}%
      <span className="font-normal text-ink-faint">vs prior {windowLabel}</span>
    </span>
  );
}

/* ── the ONE KPI anatomy: eyebrow · big number · chip · sparkline ─────────── */

function KpiCard({ label, value, unit, title, chip, sparkValues, sparkStroke, sparkFill, hero, span, footnote }: {
  label: string; value: string; unit?: string; title?: string;
  chip?: React.ReactNode; sparkValues?: number[]; sparkStroke?: string; sparkFill?: boolean;
  hero?: boolean; span?: string; footnote?: React.ReactNode;
}) {
  return (
    <div className={cn(
      "max-sm:col-span-4 flex min-w-0 flex-col rounded-(--radius-card) border border-hairline bg-ground px-5 pb-3.5 pt-[18px] shadow-(--shadow-card)",
      span ?? cn("col-span-2 lg:col-span-4", hero ? "xl:col-span-4" : "xl:col-span-2"))}>
      <div className="text-[10.5px] font-semibold uppercase tracking-[0.09em] text-ink-faint">{label}</div>
      <div className="mb-1.5 mt-[7px]">
        <span data-testid="kpi-value" title={title}
          className="font-data text-[27px] font-semibold leading-none tracking-[-0.015em] text-ink">
          {value}{unit && <span className="text-[15px] font-normal text-ink-soft"> {unit}</span>}
        </span>
      </div>
      <div className="min-h-[22px]">{chip}</div>
      <div className="mt-auto pt-2.5">
        {sparkValues
          ? <HandSpark values={sparkValues} stroke={sparkStroke ?? BLUE} fill={sparkFill} h={30} />
          : !footnote && <div style={{ height: 30 }} />}
        {/* A card may carry BOTH a spark and a footnote: the cache hit rate needs its trend and the
            caveat that makes the trend legible, and dropping one for the other was the old bug. */}
        {footnote && <div className={sparkValues ? "mt-1.5" : undefined}>{footnote}</div>}
      </div>
    </div>
  );
}

/* ── Overview: the prototype's page ───────────────────────────────────────── */

function OverviewTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["an-overview", orgId, window],
    queryFn: () => analytics.overview(orgId, window),
  });
  const cacheQ = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["an-cache", orgId, window],
    queryFn: () => analytics.cache(orgId, window),
  });
  const groupQ = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["an-groupby", orgId, window, "model"],
    queryFn: () => analytics.groupBy(orgId, window, "model"),
  });
  if (q.isError) return <QueryProblem title="Could not load analytics" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading analytics..." />;
  const d = q.data;
  if (d.totals.requests === 0) return <Empty text="No traffic in this window - send a request via Connect -> API keys, or widen the window." />;

  const t = d.totals;
  const p = d.prior_totals;
  const pReq = p?.requests ?? null;
  const wl = window;
  const series = d.series;
  const vals = (f: (b: AnalyticsPoint) => number) => series.map(f);

  return (
    <div className="grid grid-cols-4 gap-4 lg:grid-cols-8 xl:grid-cols-12">
      {/* ── the KPI strip: ONE anatomy x 6, evenly divided across the 12-column row.
           Requests lost its hero span when unit cost joined - five cards divided a
           12-column row only because one was double-width. ── */}
      <KpiCard label="Requests" value={compactNumber(t.requests)} title={fullNumber(t.requests)}
        chip={<DeltaChip current={t.requests} prior={p?.requests} priorRequests={pReq} direction="up-good" windowLabel={wl} />}
        sparkValues={vals((b) => b.requests)} sparkFill />
      <KpiCard label="Success"
        value={t.success_rate_pct == null ? "-" : `${t.success_rate_pct.toFixed(1)}%`}
        chip={<DeltaChip current={t.success_rate_pct ?? 0} prior={p?.success_rate_pct} priorRequests={pReq} direction="up-good" windowLabel={wl} />}
        sparkValues={vals((b) => b.requests === 0 ? 100 : (1 - b.failures / b.requests) * 100)}
        sparkStroke={OK} />
      <KpiCard label="Spend" value={compactUsd(Number(t.spend))} title={fullUsd(Number(t.spend))}
        chip={<DeltaChip current={Number(t.spend)} prior={p == null ? null : Number(p.spend)} priorRequests={pReq} direction="up-bad" windowLabel={wl} />}
        sparkValues={vals((b) => Number(b.spend))} />
      <KpiCard label="P95 latency"
        value={msParts(t.p95_latency_ms)?.value ?? "-"}
        unit={msParts(t.p95_latency_ms)?.unit} title={t.p95_latency_ms == null ? undefined : `${fullNumber(t.p95_latency_ms)} ms`}
        chip={<DeltaChip current={t.p95_latency_ms ?? 0} prior={p?.p95_latency_ms} priorRequests={pReq} direction="up-bad" windowLabel={wl} />}
        sparkValues={vals((b) => b.p95_latency_ms ?? 0)} />
      <KpiCard label="Tokens" value={compactNumber(t.tokens)} title={fullNumber(t.tokens)}
        chip={<DeltaChip current={t.tokens} prior={p?.tokens} priorRequests={pReq} direction="up-good" windowLabel={wl} />}
        sparkValues={vals((b) => b.tokens)} />

      {/*
        UNIT COST - the one number spend cannot give you.
        Spend rises with traffic, so a rising spend line says nothing about whether the gateway is
        getting more or less expensive per unit of work. Cost per 1k tokens holds traffic constant
        and moves only when the mix, the prices or the cache do - which is the thing a routing
        change is supposed to affect.

        Deliberately NOT "savings versus a baseline", which is the flashier KPI every competitor
        markets. That requires knowing what the requests WOULD have cost on a model they never
        touched, and Ruling E on Convergence already refuses exactly that counterfactual: the data
        does not hold it. This is a measurement; that would be a claim.
      */}
      <KpiCard label="Cost per 1k tokens"
        value={t.tokens === 0 ? "-" : fullUsd((Number(t.spend) / t.tokens) * 1000)}
        title={t.tokens === 0 ? undefined
          : `${fullUsd(Number(t.spend))} over ${fullNumber(t.tokens)} tokens`}
        chip={p == null || p.tokens === 0 ? undefined : (
          <DeltaChip current={(Number(t.spend) / Math.max(1, t.tokens)) * 1000}
            prior={(Number(p.spend) / p.tokens) * 1000}
            priorRequests={pReq} direction="up-bad" windowLabel={wl} />
        )}
        footnote={
          <p data-testid="unit-cost-note" className="text-[11px] leading-snug text-ink-faint">
            what the same work costs as the model mix, prices and cache hit rate move
          </p>
        } />

      {/* ── the signature: one quiet ledger-true sentence ── */}
      <DifferentiatorStrip totals={t} cache={cacheQ.data} modelCount={groupQ.data?.length ?? null} />

      {/* ── hero chart ── */}
      <Panel className="col-span-4 lg:col-span-8" head={
        <PanelHead label="Requests over time" right={
          <div className="flex items-center gap-3.5 text-[11.5px] text-ink-soft">
            <LegendSwatch color={BLUE}>served</LegendSwatch>
            <LegendSwatch color={DANGER}>failed</LegendSwatch>
            <span className="font-data text-xs font-medium text-primary-deep">{compactNumber(t.requests)} in {wl}</span>
          </div>
        } />
      }>
        <HeroChart data={series} height={210} />
      </Panel>

      {/* ── latency band ── */}
      <Panel className="col-span-4" head={
        <PanelHead label="Latency" right={
          <div className="flex items-center gap-3.5 text-[11.5px] text-ink-soft">
            <LegendSwatch color={BLUE}>p95</LegendSwatch>
            <LegendSwatch color={P50_GRAY}>p50</LegendSwatch>
          </div>
        } />
      }>
        <LatencyBand data={series} height={210} />
      </Panel>

      {/* ── spend by model ── */}
      <Panel className="col-span-4 lg:col-span-4 xl:col-span-6" head={
        <PanelHead label="Spend by model" right={
          <span className="font-data text-xs font-medium text-primary-deep">{compactUsd(Number(t.spend))} total</span>
        } />
      }>
        <SpendByModel rows={groupQ.data ?? []} />
      </Panel>

      {/* ── tokens in / out ── */}
      <Panel className="col-span-4 lg:col-span-4 xl:col-span-6" head={
        <PanelHead label="Tokens" right={
          <div className="flex items-center gap-3.5 text-[11.5px] text-ink-soft">
            <LegendSwatch color={BLUE_DEEP}>in | {compactNumber(series.reduce((a, b) => a + (b.prompt_tokens ?? 0), 0))}</LegendSwatch>
            <LegendSwatch color={BLUE_SOFT}>out | {compactNumber(series.reduce((a, b) => a + (b.completion_tokens ?? 0), 0))}</LegendSwatch>
          </div>
        } />
      }>
        <TokensStacked data={series} height={190} />
      </Panel>

      {/* ── the workhorse ── */}
      <div className="col-span-4 lg:col-span-8 xl:col-span-12">
        <GroupByTable orgId={orgId} window={window} />
      </div>
    </div>
  );
}

/** One quiet sentence no other gateway can say — every number ledger-derived and
 *  org-scoped (decision counts are NOT org-scopable — the P4a ruling — so they don't
 *  appear). The cache clause degrades away when there are no hits; the waiting clause
 *  needs both latency means (estimate-free math). Never fabricates. */
function DifferentiatorStrip({ totals, cache, modelCount }: {
  totals: { requests: number };
  cache?: { hits: number; hit_mean_latency_ms: number | null; miss_mean_latency_ms: number | null; saved_estimate_usd: number } | null;
  modelCount: number | null;
}) {
  const tail = modelCount != null && modelCount > 0
    ? <><b className="font-data font-medium text-ink">{modelCount}</b> model{modelCount === 1 ? "" : "s"} served{" "}
        <b className="font-data font-medium text-ink">{compactNumber(totals.requests)}</b> requests</>
    : <><b className="font-data font-medium text-ink">{compactNumber(totals.requests)}</b> requests served</>;

  let cacheClause: React.ReactNode = null;
  if (cache != null && cache.hits > 0) {
    const waiting = cache.hit_mean_latency_ms != null && cache.miss_mean_latency_ms != null
      ? cache.hits * (cache.miss_mean_latency_ms - cache.hit_mean_latency_ms) : null;
    cacheClause = (
      <>the cache paid back <b className="font-data font-medium text-ink">~{compactUsd(Number(cache.saved_estimate_usd))}</b>
        {" "}<span className="text-ink-faint">(est. at current prices)</span>
        {waiting != null && waiting > 0 && <> and saved <b className="font-data font-medium text-ink">{humanDuration(waiting)}</b> of waiting</>}
      </>
    );
  }

  return (
    <div data-testid="differentiator-strip"
      className="col-span-4 flex items-center gap-2.5 rounded-(--radius-card) border border-hairline px-[18px] py-[11px] text-[13px] text-ink-soft lg:col-span-8 xl:col-span-12"
      style={{ background: "linear-gradient(90deg,#f4f9ff,#f3fcf9 55%,#faf7ff)" }}>
      <span className="size-1.5 shrink-0 rounded-full bg-primary" aria-hidden />
      <span>This window {cacheClause ?? tail}{cacheClause && <> | {tail}</>}.</span>
    </div>
  );
}

function humanDuration(msTotal: number): string {
  if (msTotal >= 60_000) return `${Math.round(msTotal / 60_000)} min`;
  if (msTotal >= 1_000) return `${(msTotal / 1_000).toFixed(msTotal < 10_000 ? 1 : 0)} s`;
  return `${Math.round(msTotal)} ms`;
}

/* ── panels ───────────────────────────────────────────────────────────────── */

function Panel({ className, head, children }: {
  className?: string; head: React.ReactNode; children: React.ReactNode;
}) {
  return (
    <div className={cn("rounded-(--radius-card) border border-hairline bg-ground px-5 pb-3.5 pt-[18px] shadow-(--shadow-card)", className)}>
      {head}
      {children}
    </div>
  );
}

function PanelHead({ label, right }: { label: string; right?: React.ReactNode }) {
  return (
    <div className="mb-3 flex items-baseline justify-between gap-2">
      <span className="text-[11px] font-semibold uppercase tracking-[0.09em] text-ink-faint">{label}</span>
      {right}
    </div>
  );
}

function LegendSwatch({ color, children }: { color: string; children: React.ReactNode }) {
  return (
    <span className="flex items-center gap-[5px]">
      <i className="inline-block size-2 rounded-[2.5px]" style={{ background: color }} aria-hidden />
      {children}
    </span>
  );
}

/* ── the hero: gradient area, 3 gridlines, calm danger floor, live-edge dot ── */

function lastPointDot(color: string, lastIndex: number) {
  // static live-edge marker on the final bucket — no custom animation (motion system only)
  return function Dot(props: { cx?: number; cy?: number; index?: number }) {
    const { cx, cy, index } = props;
    if (cx == null || cy == null || index !== lastIndex) return <g />;
    return (
      <g>
        <circle cx={cx} cy={cy} r={7} fill={color} opacity={0.15} />
        <circle cx={cx} cy={cy} r={3.2} fill={color} />
      </g>
    );
  };
}

function HeroChart({ data, height }: { data: AnalyticsPoint[]; height: number }) {
  const maxReq = Math.max(1, ...data.map((b) => b.requests));
  return (
    <ChartBoundary height={height}>
    <ResponsiveContainer width="100%" height={height}>
      <ComposedChart data={data} margin={{ top: 8, right: 12, bottom: 0, left: -18 }}>
        <defs>
          <linearGradient id="hero-fill" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0" stopColor="#3565f0" stopOpacity={0.16} />
            <stop offset="1" stopColor="#3565f0" stopOpacity={0} />
          </linearGradient>
        </defs>
        <CartesianGrid stroke="#eef0f4" vertical={false} />
        <XAxis dataKey="t" tickFormatter={dt} tick={axisTick} axisLine={false} tickLine={false}
          minTickGap={90} interval="preserveStartEnd" />
        <YAxis tick={axisTick} axisLine={false} tickLine={false} tickCount={3}
          domain={[0, Math.ceil(maxReq * 1.1)]} tickFormatter={(v) => compactNumber(Number(v))} />
        <Tooltip labelFormatter={(x) => dt(Number(x))} contentStyle={tooltipStyle}
          formatter={(v) => fullNumber(Number(v))} />
        <Area type="monotone" dataKey="requests" name="served" stroke={BLUE} strokeWidth={2.2}
          strokeLinecap="round" fill="url(#hero-fill)" isAnimationActive={false}
          dot={lastPointDot("#3565f0", data.length - 1)} activeDot={{ r: 3 }} />
        <Area type="monotone" dataKey="failures" name="failed" stroke={DANGER} strokeWidth={1.4}
          fill="none" opacity={0.85} isAnimationActive={false} />
      </ComposedChart>
    </ResponsiveContainer>
    </ChartBoundary>
  );
}

/* ── the latency band: p50/p95 filled between at 7% blue ─────────────────── */

function LatencyBand({ data, height }: { data: AnalyticsPoint[]; height: number }) {
  const band = data.map((b) => ({
    ...b,
    band: b.p50_latency_ms != null && b.p95_latency_ms != null
      ? [b.p50_latency_ms, b.p95_latency_ms] : [null, null],
  }));
  return (
    <ChartBoundary height={height}>
    <ResponsiveContainer width="100%" height={height}>
      <ComposedChart data={band} margin={{ top: 8, right: 12, bottom: 0, left: -6 }}>
        <CartesianGrid stroke="#eef0f4" vertical={false} />
        <XAxis dataKey="t" tickFormatter={dt} tick={axisTick} axisLine={false} tickLine={false}
          minTickGap={90} interval="preserveStartEnd" />
        <YAxis tick={axisTick} axisLine={false} tickLine={false} tickCount={3} width={56}
          tickFormatter={(v) => compactMs(Number(v))} />
        <Tooltip labelFormatter={(x) => dt(Number(x))} contentStyle={tooltipStyle}
          formatter={(v) => Array.isArray(v) ? v.map((x) => x == null ? "-" : `${Math.round(Number(x))} ms`).join(" - ")
            : v == null ? "-" : `${Math.round(Number(v))} ms`} />
        {/* the band: filled between p50 and p95 at 7% blue */}
        <Area type="monotone" dataKey="band" stroke="none" fill="#3565f0" fillOpacity={0.07}
          connectNulls={false} isAnimationActive={false} />
        <Area type="monotone" dataKey="p95_latency_ms" name="p95" stroke={BLUE} strokeWidth={2}
          fill="none" connectNulls={false} dot={{ r: 2.5, fill: "#3565f0", strokeWidth: 0 }} isAnimationActive={false} />
        <Area type="monotone" dataKey="p50_latency_ms" name="p50" stroke={P50_GRAY} strokeWidth={1.6}
          fill="none" connectNulls={false} dot={{ r: 2, fill: P50_GRAY, strokeWidth: 0 }} isAnimationActive={false} />
      </ComposedChart>
    </ResponsiveContainer>
    </ChartBoundary>
  );
}

/* ── tokens: two-tone stacked bars (IN deep, OUT soft) ────────────────────── */

function TokensStacked({ data, height }: { data: AnalyticsPoint[]; height: number }) {
  return (
    <ChartBoundary height={height}>
    <ResponsiveContainer width="100%" height={height}>
      <BarChart data={data} margin={{ top: 8, right: 12, bottom: 0, left: -18 }}>
        <CartesianGrid stroke="#eef0f4" vertical={false} />
        <XAxis dataKey="t" tickFormatter={dt} tick={axisTick} axisLine={false} tickLine={false}
          minTickGap={90} interval="preserveStartEnd" />
        <YAxis tick={axisTick} axisLine={false} tickLine={false} tickCount={3}
          tickFormatter={(v) => compactNumber(Number(v))} />
        <Tooltip labelFormatter={(x) => dt(Number(x))} contentStyle={tooltipStyle}
          formatter={(v) => fullNumber(Number(v))} />
        <Bar dataKey="prompt_tokens" name="in" stackId="tok" fill={BLUE_DEEP}
          radius={[3, 3, 0, 0]} isAnimationActive={false} />
        <Bar dataKey="completion_tokens" name="out" stackId="tok" fill={BLUE_SOFT}
          radius={[3, 3, 0, 0]} isAnimationActive={false} />
      </BarChart>
    </ResponsiveContainer>
    </ChartBoundary>
  );
}

/* ── spend by model: top-5, single blue with a descending opacity ramp ────── */

const RAMP = [1, 0.78, 0.56, 0.4, 0.28];

function SpendByModel({ rows }: { rows: GroupRow[] }) {
  const top5 = [...rows].filter((r) => Number(r.cost) > 0)
    .sort((a, b) => Number(b.cost) - Number(a.cost)).slice(0, 5);
  if (top5.length === 0) {
    return <p className="py-6 text-center text-sm text-ink-soft">No priced spend in this window.</p>;
  }
  const max = Number(top5[0].cost);
  return (
    <div className="space-y-3 py-1">
      {top5.map((r, i) => (
        <div key={r.value ?? "-"} className="flex items-center gap-3">
          <span className="w-36 truncate text-xs text-ink" title={r.value ?? "-"}>{r.value ?? "-"}</span>
          <div className="flex-1">
            <div className="h-3 rounded-[4px] bg-primary"
              style={{ width: `${Math.max(2, (Number(r.cost) / max) * 100)}%`, opacity: RAMP[i] }} />
          </div>
          <span className="w-20 text-right font-data text-[11.5px] text-ink-soft" title={fullUsd(Number(r.cost))}>
            {compactUsd(Number(r.cost))}
          </span>
        </div>
      ))}
    </div>
  );
}

/* ── the workhorse table ──────────────────────────────────────────────────── */

function GroupByTable({ orgId, window, fixedDimension }: {
  orgId: string; window: AnalyticsWindow; fixedDimension?: "model";
}) {
  const [dimension, setDimension] = useState<"model" | "provider" | "key">(fixedDimension ?? "model");
  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["an-groupby", orgId, window, dimension],
    queryFn: () => analytics.groupBy(orgId, window, dimension),
  });
  const keyList = useQuery({
    queryKey: ["keys", orgId], queryFn: () => keys.list(orgId), enabled: dimension === "key",
  });
  const keyName = useMemo(() => {
    const m = new Map<string, string>();
    for (const k of keyList.data ?? []) m.set(k.id, `${k.label ?? "unlabeled"} | ${k.key_prefix}...`);
    return m;
  }, [keyList.data]);
  // model → provider, joined client-side from the registry (same pattern as key label·prefix)
  const modelList = useQuery({ queryKey: ["models"], queryFn: models.list, enabled: dimension === "model" });
  const providerOf = useMemo(() => {
    const m = new Map<string, string>();
    for (const mo of modelList.data ?? []) {
      m.set(mo.model_id, mo.provider_name);
      for (const a of mo.aliases ?? []) m.set(a, mo.provider_name);
    }
    return m;
  }, [modelList.data]);

  const collection = useCollection(q.data ?? [], row => `${row.value ?? ""} ${dimension === "model" ? providerOf.get(row.value ?? "") ?? "" : ""}`);
  if (q.isError) return <QueryProblem title="Could not load analytics" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading analytics..." />;
  const totalSpend = q.data.reduce((a, r) => a + Number(r.cost), 0);

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between">
        <span className="text-[11px] font-semibold uppercase tracking-[0.09em] text-ink-faint">
          By {fixedDimension ?? dimension}
        </span>
        {!fixedDimension && (
          <div className="flex items-center gap-2">
            <Label htmlFor="an-dim" className="text-xs text-ink-faint">Group by</Label>
            <Select value={dimension} onValueChange={(v) => setDimension(v as typeof dimension)}>
              <SelectTrigger id="an-dim" className="h-8 w-36"><SelectValue /></SelectTrigger>
              <SelectContent>
                <SelectItem value="model">Model</SelectItem>
                <SelectItem value="provider">Provider</SelectItem>
                <SelectItem value="key">API key</SelectItem>
              </SelectContent>
            </Select>
          </div>
        )}
      </div>
      <CollectionBrowser collection={collection} label="analytics rows" />
      {q.data.length === 0 ? <Empty text="No traffic in this window." /> : (
        <RegistryTable head={
          <><Th>{dimension === "key" ? "Key" : dimension === "provider" ? "Provider" : "Model"}</Th>
            <Th>Trend</Th><Th className="text-right">Requests</Th><Th className="text-right">Success</Th>
            <Th className="text-right">Tokens in</Th><Th className="text-right">Tokens out</Th>
            <Th className="text-right">Spend</Th><Th className="text-right">P95</Th></>
        }>
          {collection.visible.map((r: GroupRow) => (
            <tr key={r.value ?? "(none)"} className="transition-colors hover:bg-surface">
              <Td>
                <span className="text-[13px] font-medium text-ink">
                  {dimension === "key" && r.value ? (keyName.get(r.value) ?? `${r.value.slice(0, 8)}...`) : (r.value ?? "-")}
                </span>
                {dimension === "model" && (
                  <span className="mt-px block font-data text-[11px] text-ink-faint">
                    {(r.value && providerOf.get(r.value)) ?? "-"}
                  </span>
                )}
              </Td>
              <Td>
                <div className="w-[90px]">
                  <HandSpark values={(r.spark ?? []).map(([, v]) => v)} w={90} h={22} />
                </div>
              </Td>
              <Td className="text-right"><span className="font-data text-ink" title={fullNumber(r.requests)}>{compactNumber(r.requests)}</span></Td>
              <Td className="text-right font-data">
                <span className={r.success_rate_pct != null && r.success_rate_pct < 99 ? "text-[#c4373d]" : "text-[#0c8a67]"}>
                  {r.success_rate_pct == null ? "-" : `${r.success_rate_pct.toFixed(1)}%`}
                </span>
              </Td>
              <Td className="text-right"><span className="font-data text-ink-soft" title={fullNumber(r.prompt_tokens)}>{compactNumber(r.prompt_tokens)}</span></Td>
              <Td className="text-right"><span className="font-data text-ink-soft" title={fullNumber(r.completion_tokens)}>{compactNumber(r.completion_tokens)}</span></Td>
              <Td className="text-right">
                <span className="font-data text-ink" title={fullUsd(Number(r.cost))}>{compactUsd(Number(r.cost))}</span>
                <span className="relative mt-[5px] block h-[3px] overflow-hidden rounded-[2px] bg-hairline">
                  <i className="absolute inset-y-0 left-0 rounded-[2px] bg-primary"
                    style={{ width: `${totalSpend === 0 ? 0 : (Number(r.cost) / totalSpend) * 100}%` }} />
                </span>
              </Td>
              <Td className="text-right font-data text-ink-soft">{ms(r.p95_latency_ms)}</Td>
            </tr>
          ))}
        </RegistryTable>
      )}
    </div>
  );
}

/* ── Models tab ───────────────────────────────────────────────────────────── */

function ModelsTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-groupby", orgId, window, "model"],
    queryFn: () => analytics.groupBy(orgId, window, "model"),
  });
  if (q.isError) return <QueryProblem title="Could not load analytics" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading analytics..." />;
  if (q.data.length === 0) return <Empty text="No traffic in this window." />;
  const totalSpend = q.data.reduce((a, r) => a + Number(r.cost), 0);

  return (
    <div className="space-y-4">
      <Panel head={
        <PanelHead label="Spend by model" right={
          <span className="font-data text-xs font-medium text-primary-deep">{compactUsd(totalSpend)} total</span>
        } />
      }>
        <SpendByModel rows={q.data} />
      </Panel>
      <GroupByTable orgId={orgId} window={window} fixedDimension="model" />
    </div>
  );
}

/* ── Cache tab ────────────────────────────────────────────────────────────── */

function CacheTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-cache", orgId, window],
    queryFn: () => analytics.cache(orgId, window),
  });
  if (q.isError) return <QueryProblem title="Could not load analytics" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading analytics..." />;
  const d = q.data;
  if (d.hits + d.misses === 0) return <Empty text="No cache activity in this window - the semantic cache may not be enabled, or there was no traffic." />;

  const delta = d.hit_mean_latency_ms != null && d.miss_mean_latency_ms != null
    ? d.miss_mean_latency_ms - d.hit_mean_latency_ms : null;
  const hitVals = d.series.map((b) => b.hits);

  return (
    <div className="grid grid-cols-4 gap-4 lg:grid-cols-8 xl:grid-cols-12">
      <KpiCard label="Hit rate" value={d.hit_rate_pct == null ? "-" : `${d.hit_rate_pct.toFixed(1)}%`}
        sparkValues={hitVals} span="col-span-2 lg:col-span-4 xl:col-span-3"
        footnote={
          <p data-testid="cache-multiturn-caveat" className="text-[11px] leading-snug text-ink-faint">
            a follow-up turn only hits after an identical prior conversation, so a low rate on chat
            traffic is the cache working, not failing
          </p>
        } />
      <KpiCard label="Hits / misses"
        value={`${compactNumber(d.hits)} / ${compactNumber(d.misses)}`}
        title={`${fullNumber(d.hits)} hits, ${fullNumber(d.misses)} misses`} span="col-span-2 lg:col-span-4 xl:col-span-3" />
      <KpiCard label="Latency saved per hit"
        value={delta == null ? "-" : compactNumber(Math.round(delta))}
        unit={delta == null ? undefined : "ms"} span="col-span-2 lg:col-span-4 xl:col-span-3" />
      <KpiCard span="col-span-2 lg:col-span-4 xl:col-span-3" label="Spend avoided" value={`~${compactUsd(Number(d.saved_estimate_usd))}`}
        title={fullUsd(Number(d.saved_estimate_usd))}
        footnote={
          <p data-testid="cache-estimate-label" className="text-[11px] leading-snug text-ink-faint">
            estimated at current prices - hit tokens × today's registry rates. Where a model has no
            declared prompt-cache rate, cached tokens are priced at its full input rate, so this
            figure is the generous end of the range, never the flattering one.
          </p>
        } />

      <Panel className="col-span-4 lg:col-span-8 xl:col-span-12" head={
        <PanelHead label="Hits vs misses" right={
          <div className="flex items-center gap-3.5 text-[11.5px] text-ink-soft">
            <LegendSwatch color={BLUE}>hits</LegendSwatch>
            <LegendSwatch color={INK_SOFT}>misses</LegendSwatch>
            {d.hit_rate_pct != null &&
              <span className="font-data text-xs font-medium text-primary-deep">{d.hit_rate_pct.toFixed(1)}% hit rate</span>}
          </div>
        } />
      }>
        <ChartBoundary height={200}>
        <ResponsiveContainer width="100%" height={200}>
          <AreaChart data={d.series} margin={{ top: 8, right: 12, bottom: 0, left: -18 }}>
            <defs>
              <linearGradient id="grad-hits" x1="0" y1="0" x2="0" y2="1">
                <stop offset="0" stopColor="#3565f0" stopOpacity={0.16} />
                <stop offset="1" stopColor="#3565f0" stopOpacity={0} />
              </linearGradient>
            </defs>
            <CartesianGrid stroke="#eef0f4" vertical={false} />
            <XAxis dataKey="t" tickFormatter={dt} tick={axisTick} axisLine={false} tickLine={false}
              minTickGap={90} interval="preserveStartEnd" />
            <YAxis tick={axisTick} axisLine={false} tickLine={false} tickCount={3} />
            <Tooltip labelFormatter={(x) => dt(Number(x))} contentStyle={tooltipStyle} />
            <Area type="monotone" dataKey="hits" stroke={BLUE} strokeWidth={2} fill="url(#grad-hits)" isAnimationActive={false} />
            <Area type="monotone" dataKey="misses" stroke={INK_SOFT} strokeWidth={1.4} fill={INK_SOFT} fillOpacity={0.04} isAnimationActive={false} />
          </AreaChart>
        </ResponsiveContainer>
        </ChartBoundary>
      </Panel>
    </div>
  );
}

/* ── Errors tab ───────────────────────────────────────────────────────────── */

function ErrorsTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-errors", orgId, window],
    queryFn: () => analytics.errors(orgId, window),
  });
  if (q.isError) return <QueryProblem title="Could not load analytics" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading analytics..." />;
  const d = q.data;
  const totalFailures = d.by_type.reduce((a, b) => a + b.count, 0);
  if (totalFailures === 0) return <Empty text="No failures in this window - that's the good kind of empty. Pre-auth failures (bad keys) live in metrics and logs." />;

  const top = d.by_type.slice(0, 5);
  const other = d.by_type.slice(5).reduce((a, b) => a + b.count, 0);
  const donut = [...top.map((e) => ({ name: e.key, value: e.count })),
                 ...(other > 0 ? [{ name: "other", value: other }] : [])];

  return (
    <div className="grid grid-cols-4 gap-4 lg:grid-cols-8 xl:grid-cols-12">
      <Panel className="col-span-4 lg:col-span-4 xl:col-span-6" head={
        <PanelHead label="Failures over time" right={
          <span className="font-data text-xs font-medium text-primary-deep">{compactNumber(totalFailures)} in window</span>
        } />
      }>
        <ChartBoundary height={190}>
        <ResponsiveContainer width="100%" height={190}>
          <AreaChart data={d.series} margin={{ top: 8, right: 12, bottom: 0, left: -18 }}>
            <defs>
              <linearGradient id="grad-fail" x1="0" y1="0" x2="0" y2="1">
                <stop offset="0" stopColor="#e5484d" stopOpacity={0.2} />
                <stop offset="1" stopColor="#e5484d" stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <CartesianGrid stroke="#eef0f4" vertical={false} />
            <XAxis dataKey="t" tickFormatter={dt} tick={axisTick} axisLine={false} tickLine={false}
              minTickGap={90} interval="preserveStartEnd" />
            <YAxis tick={axisTick} axisLine={false} tickLine={false} tickCount={3} />
            <Tooltip labelFormatter={(x) => dt(Number(x))} contentStyle={tooltipStyle} />
            <Area type="monotone" dataKey="failures" stroke={DANGER} strokeWidth={1.5}
              fill="url(#grad-fail)" isAnimationActive={false} />
          </AreaChart>
        </ResponsiveContainer>
        </ChartBoundary>
      </Panel>

      <Panel className="col-span-4 lg:col-span-4 xl:col-span-6" head={<PanelHead label="Error composition" />}>
        <div className="flex items-center gap-4">
          <PieChart width={180} height={180}>
            <Pie data={donut} dataKey="value" nameKey="name" innerRadius={54} outerRadius={80}
              paddingAngle={2} isAnimationActive={false}>
              {donut.map((_, i) => <Cell key={i} fill={SLICES[i % SLICES.length]} />)}
            </Pie>
            <Tooltip contentStyle={tooltipStyle} />
          </PieChart>
          <div className="min-w-0 flex-1 space-y-1.5">
            {donut.map((s, i) => (
              <div key={s.name} className="flex items-center gap-2 text-xs">
                <span className="size-2 shrink-0 rounded-full" style={{ background: SLICES[i % SLICES.length] }} />
                <span className="min-w-0 flex-1 truncate font-data text-ink" title={s.name}>{s.name}</span>
                <span className="font-data text-ink-soft" title={fullNumber(s.value)}>{compactNumber(s.value)}</span>
              </div>
            ))}
          </div>
        </div>
      </Panel>

      <div className="col-span-4 lg:col-span-4 xl:col-span-6"><BreakdownCard title="By status" rows={d.by_status} /></div>
      <div className="col-span-4 lg:col-span-4 xl:col-span-6"><BreakdownCard title="By model" rows={d.by_model} /></div>
    </div>
  );
}

function BreakdownCard({ title, rows }: {
  title: string; rows: { key: string; count: number }[];
}) {
  const max = Math.max(1, ...rows.map((r) => r.count));
  return (
    <div className="rounded-(--radius-card) border border-hairline bg-ground px-5 pb-4 pt-[18px] shadow-(--shadow-card)">
      <PanelHead label={title} />
      <div className="space-y-2">
        {rows.map((r) => (
          <div key={r.key} className="flex items-center gap-2">
            <span className="w-44 shrink-0"><span
              className="inline-block max-w-full truncate rounded-md bg-danger/10 px-1.5 py-0.5 align-middle font-data text-[11px] font-medium text-danger"
              title={r.key}>{r.key}</span></span>
            <div className="h-2 flex-1 overflow-hidden rounded-full bg-surface">
              <div className="h-full rounded-full bg-danger/60" style={{ width: `${(r.count / max) * 100}%` }} />
            </div>
            <span className="w-10 text-right font-data text-xs text-ink-soft" title={fullNumber(r.count)}>{compactNumber(r.count)}</span>
          </div>
        ))}
      </div>
    </div>
  );
}

/* ── shared chart bits ────────────────────────────────────────────────────── */

const axisTick = { fontSize: 10, fill: INK_FAINT, fontFamily: "var(--font-mono)" } as const;
const tooltipStyle = {
  borderRadius: 10, border: `1px solid ${HAIRLINE}`, fontSize: 12,
  fontFamily: "var(--font-mono)", boxShadow: "var(--shadow-card)",
} as const;

function dt(t: number) {
  const d = new Date(t * 1000);
  return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}
