import { PageTitle } from "@/components/workspace/PageTitle";
import { useState } from "react";
import { QueryLoading, QueryProblem, RefreshControls } from "@/components/observe/QueryStatus";
import { useQuery } from "@tanstack/react-query";
import { Area, AreaChart, CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from "recharts";
import { Telescope } from "lucide-react";
import { useAuth } from "@/auth/AuthContext";
import { observeMetrics, type MetricPoint, type Overview as OverviewData } from "@/lib/observe";
import { msParts } from "@/lib/format";

/**
 * Observe → Overview (P4b): the operator's global-health instrument. ADMIN-only-global
 * (RULED — no metric carries a tenant label, by CardinalityGate design; a tenant's view is
 * the ledger-backed Requests page). Golden signals up top; the DIFFERENTIATOR ROW — cache
 * economics + the learning router — is the page's signature: the gateway-specific measurements. Prometheus absent is a DESIGNED state, not an error.
 *
 * Chart discipline: the one blue for the primary series, inks for context lines, aurora
 * NEVER as data colors (light, not data). Numbers in Geist Mono. Calm, precise, working.
 */

const BLUE = "var(--color-primary)";
const INK_SOFT = "#5a5e6e";
const INK_FAINT = "var(--color-ink-faint)";
const HAIRLINE = "#e9ebf0";
const DANGER = "var(--color-danger)";

export default function Overview() {
  const { me } = useAuth();
  const [live, setLive] = useState(true);
  const overview = useQuery({
    queryKey: ["observe-overview"],
    queryFn: observeMetrics.overview,
    refetchOnWindowFocus: live,
    refetchOnReconnect: live,
    refetchInterval: live ? 10_000 : false,   // the observe cadence, shared with the other seven observe pages
    enabled: me?.role === "ADMIN",
  });

  return (
    <div>
      <div>
        <PageTitle page="overview" className="text-2xl font-semibold tracking-tight text-ink">Overview</PageTitle>
        <p className="mt-1 text-sm text-ink-soft">Gateway health across all tenants - the operator's view, from Prometheus.</p>
      </div>

      {me?.role === "ADMIN" && <div className="mt-4 flex flex-wrap items-center justify-between gap-3">
        <p className="text-xs text-ink-soft">All organizations{overview.data?.available ? ` | Last ${overview.data.window_minutes} minutes` : ""}</p>
        <RefreshControls updatedAt={overview.dataUpdatedAt} fetching={overview.isFetching} live={live}
          onLiveChange={setLive} onRefresh={() => void overview.refetch()} />
      </div>}
      {overview.isError && <QueryProblem title="Could not refresh gateway metrics" stale={!!overview.data}
        onRetry={() => void overview.refetch()} />}

      {me?.role !== "ADMIN" ? (
        <NotConfigured title="Overview is the operator's view"
          body="Global metrics carry no per-tenant labels, so this page is admin-only. Your organization's requests live under Observe -> Requests." />
      ) : overview.isLoading ? (
        <QueryLoading label="Loading gateway metrics..." />
      ) : overview.isError && !overview.data ? null : !overview.data || !overview.data.available ? (
        <NotConfigured title="Metrics backend unavailable"
          body={`The gateway couldn't reach Prometheus${overview.data?.reason ? ` - ${overview.data.reason}` : ""}. Start the full docker compose (it includes Prometheus scraping the gateway), or point pointsman.observability.prometheus.url at your own Prometheus.`} />
      ) : (
        <Instrument data={overview.data} />
      )}
    </div>
  );
}

/** The designed absent state — direction, not mood (never a broken chart). */
function NotConfigured({ title, body }: { title: string; body: string }) {
  return (
    <div data-testid="metrics-unavailable"
      className="animate-rise-in mt-6 rounded-(--radius-card) border border-hairline bg-surface/50 p-10 text-center">
      <Telescope className="mx-auto mb-3 size-6 text-ink-faint" aria-hidden />
      <h2 className="text-lg font-semibold tracking-tight text-ink">{title}</h2>
      <p className="mx-auto mt-2 max-w-xl text-sm leading-relaxed text-ink-soft">{body}</p>
    </div>
  );
}

function Instrument({ data }: { data: OverviewData }) {
  const latest = (pts: MetricPoint[] | null | undefined) =>
    pts && pts.length > 0 ? pts[pts.length - 1].v : null;

  const rate = latest(data.request_rate_per_min);
  const p95 = latest(data.latency_ms?.p95);
  const err = latest(data.error_rate_pct);
  const cache = data.cache;

  return (
    <div className="mt-6 space-y-6">
      {/* golden signals — quiet, instrument-like */}
      <div className="grid grid-cols-2 gap-4 lg:grid-cols-4">
        <Stat label="Request rate" value={rate == null ? "-" : rate.toFixed(1)} unit="req/min" delay={0} />
        <Stat label="P95 latency" value={msParts(p95)?.value ?? "-"} unit={msParts(p95)?.unit ?? "ms"} delay={40} />
        <Stat label="Error rate" value={err == null ? "-" : err.toFixed(2)} unit="%" tone={err != null && err > 1 ? "danger" : undefined} delay={80} />
        <Stat label="Cache hit rate" value={cache?.hit_rate_pct == null ? "-" : cache.hit_rate_pct.toFixed(0)} unit="%" delay={120} />
      </div>

      <div className="grid gap-4 lg:grid-cols-2">
        <ChartCard title="Requests per minute" delay={160}>
          <ResponsiveContainer width="100%" height={180}>
            <AreaChart data={data.request_rate_per_min ?? []} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
              <CartesianGrid stroke={HAIRLINE} vertical={false} />
              <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
              <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
              <Tooltip labelFormatter={(t) => hhmm(Number(t))} contentStyle={tooltipStyle} />
              <Area type="monotone" dataKey="v" name="req/min" stroke={BLUE} strokeWidth={1.75}
                fill={BLUE} fillOpacity={0.08} isAnimationActive={false} />
            </AreaChart>
          </ResponsiveContainer>
        </ChartCard>

        <ChartCard title="Latency (ms)" delay={200}>
          <ResponsiveContainer width="100%" height={180}>
            <LineChart margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
              <CartesianGrid stroke={HAIRLINE} vertical={false} />
              <XAxis dataKey="t" type="number" domain={["dataMin", "dataMax"]}
                tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} allowDuplicatedCategory={false} />
              <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
              <Tooltip labelFormatter={(t) => hhmm(Number(t))} contentStyle={tooltipStyle} />
              {/* p95 is THE line (the one blue); p50/p99 are context in inks */}
              <Line data={data.latency_ms?.p50 ?? []} dataKey="v" name="p50" stroke={INK_FAINT} strokeWidth={1.25} dot={false} isAnimationActive={false} />
              <Line data={data.latency_ms?.p95 ?? []} dataKey="v" name="p95" stroke={BLUE} strokeWidth={1.75} dot={false} isAnimationActive={false} />
              <Line data={data.latency_ms?.p99 ?? []} dataKey="v" name="p99" stroke={INK_SOFT} strokeWidth={1.25} strokeDasharray="4 3" dot={false} isAnimationActive={false} />
            </LineChart>
          </ResponsiveContainer>
        </ChartCard>
      </div>

      {/* THE SIGNATURE ROW — cache estimates and observed learning activity */}
      <div data-testid="differentiator-row" className="grid gap-4 lg:grid-cols-2">
        <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-5 shadow-(--shadow-card)" style={{ animationDelay: "240ms" }}>
          <div className="text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">Cache savings estimate</div>
          <div className="mt-2 flex items-baseline gap-2">
            <span className="font-data text-3xl font-semibold text-ink">
              {cache?.cost_saved_usd == null ? "Unavailable" : `$${cache.cost_saved_usd.toFixed(4)}`}
            </span>
            <span className="text-sm text-ink-soft">estimated provider spend avoided</span>
          </div>
          <p className="mt-2 font-data text-xs text-ink-faint">
            {cache ? `${cache.hits} hits | ${cache.misses} misses` : "cache metrics unavailable"}
            {data.spend ? ` | $${data.spend.window_usd.toFixed(4)} spent last ${data.window_minutes}m` : ""}
          </p>
        </div>
        <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-5 shadow-(--shadow-card)" style={{ animationDelay: "280ms" }}>
          <div className="text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">Learning activity</div>
          <div className="mt-2 flex items-baseline gap-2">
            <span className="font-data text-3xl font-semibold text-ink">{data.bandit?.decisions ?? "Unavailable"}</span>
            <span className="text-sm text-ink-soft">bandit decisions last {data.window_minutes}m</span>
          </div>
          <p className="mt-2 font-data text-xs text-ink-faint">
            {data.bandit
              ? `${data.bandit.rewards_delivered} rewards delivered${data.bandit.params_age_seconds != null ? ` | params ${Math.round(data.bandit.params_age_seconds)}s old` : ""}`
              : "learning metrics unavailable"}
          </p>
        </div>
      </div>

      {/* error-rate strip — present but quiet unless it isn't */}
      <ChartCard title="Error rate (%)" delay={320}>
        <ResponsiveContainer width="100%" height={120}>
          <AreaChart data={data.error_rate_pct ?? []} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
            <CartesianGrid stroke={HAIRLINE} vertical={false} />
            <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
            <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} domain={[0, "auto"]} />
            <Tooltip labelFormatter={(t) => hhmm(Number(t))} contentStyle={tooltipStyle} />
            <Area type="monotone" dataKey="v" name="errors %" stroke={DANGER} strokeWidth={1.5}
              fill={DANGER} fillOpacity={0.06} isAnimationActive={false} />
          </AreaChart>
        </ResponsiveContainer>
      </ChartCard>
    </div>
  );
}

function Stat({ label, value, unit, tone, delay }: {
  label: string; value: string; unit: string; tone?: "danger"; delay: number;
}) {
  return (
    <div className="metric-panel animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)"
      style={{ animationDelay: `${delay}ms` }}>
      <div className="text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">{label}</div>
      <div className="mt-1.5 flex items-baseline gap-1.5">
        <span className={`font-data text-2xl font-semibold ${tone === "danger" ? "text-danger" : "text-ink"}`}>{value}</span>
        <span className="text-xs text-ink-faint">{unit}</span>
      </div>
    </div>
  );
}

function ChartCard({ title, children, delay }: { title: string; children: React.ReactNode; delay: number }) {
  return (
    <div className="chart-panel animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)"
      style={{ animationDelay: `${delay}ms` }}>
      <div className="mb-2 text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">{title}</div>
      {children}
    </div>
  );
}

const axisTick = { fontSize: 11, fill: INK_FAINT, fontFamily: "var(--font-mono)" } as const;
const tooltipStyle = {
  borderRadius: 10, border: `1px solid ${HAIRLINE}`, fontSize: 12,
  fontFamily: "var(--font-mono)", boxShadow: "var(--shadow-card)",
} as const;

function hhmm(t: number) {
  const d = new Date(t * 1000);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}
