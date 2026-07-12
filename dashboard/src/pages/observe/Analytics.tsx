import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Area, AreaChart, CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from "recharts";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { useAuth } from "@/auth/AuthContext";
import { analytics, type AnalyticsWindow, type GroupRow } from "@/lib/observe";
import { orgs } from "@/lib/orgs";
import { keys } from "@/lib/keys";
import { cn } from "@/lib/utils";

/**
 * Observe → Analytics (Phase B): the Portkey-style dashboard, LEDGER-backed — works on every
 * install, zero external backend, org-scoped for every role (the tenant counterpart to the
 * ADMIN-only metrics Overview). Four tabs; the GROUP-BY TABLE is the workhorse, charts are
 * its context. Honest-data rules: money/token aggregates are success-only, latency excludes
 * pre-V14 NULLs (gaps, not zeros), the cache dollar figure is ALWAYS labeled an estimate.
 * The one blue for primary series; inks for context; aurora never as data colors.
 */

const BLUE = "var(--color-primary)";
const INK_SOFT = "#5a5e6e";
const INK_FAINT = "#8f93a3";
const HAIRLINE = "#e9ebf0";
const DANGER = "var(--color-danger)";
const OK = "var(--color-ok)";

type Tab = "overview" | "models" | "cache" | "errors";

export default function Analytics() {
  const { me } = useAuth();
  const orgList = useQuery({ queryKey: ["orgs"], queryFn: orgs.list, enabled: me?.orgId == null });
  const [pickedOrg, setPickedOrg] = useState<string | null>(null);
  const orgId = me?.orgId ?? pickedOrg ?? (orgList.data && orgList.data[0]?.id) ?? null;

  const [tab, setTab] = useState<Tab>("overview");
  const [window, setWindow] = useState<AnalyticsWindow>("24h");

  return (
    <div>
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-semibold tracking-tight text-ink">Analytics</h1>
          <p className="mt-1 text-sm text-ink-soft">Your organization's traffic, from the usage ledger — no external backend required.</p>
        </div>
        <div className="flex items-end gap-3">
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

      {/* tabs — quiet, structural */}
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

      {!orgId ? <div className="h-40" aria-busy="true" /> : (
        <div key={tab} className="animate-page-in mt-6">
          {tab === "overview" && <OverviewTab orgId={orgId} window={window} />}
          {tab === "models" && <GroupByTab orgId={orgId} window={window} fixedDimension="model" />}
          {tab === "cache" && <CacheTab orgId={orgId} window={window} />}
          {tab === "errors" && <ErrorsTab orgId={orgId} window={window} />}
        </div>
      )}
    </div>
  );
}

/** The honest empty state — direction, not mood. */
function Empty({ text }: { text: string }) {
  return (
    <div data-testid="analytics-empty"
      className="rounded-(--radius-card) border border-hairline bg-surface/50 p-10 text-center text-sm text-ink-soft">
      {text}
    </div>
  );
}

/* ── Overview ─────────────────────────────────────────────────────────────── */

function OverviewTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-overview", orgId, window],
    queryFn: () => analytics.overview(orgId, window),
  });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const d = q.data;
  if (d.totals.requests === 0) return <Empty text="No traffic in this window — send a request via Connect → API keys, or widen the window." />;

  const t = d.totals;
  return (
    <div className="space-y-5">
      <div className="grid grid-cols-2 gap-4 lg:grid-cols-5">
        <Stat label="Requests" value={String(t.requests)} delay={0} />
        <Stat label="Success rate" value={t.success_rate_pct == null ? "—" : `${t.success_rate_pct.toFixed(1)}%`} delay={40} />
        <Stat label="Spend" value={`$${Number(t.spend).toFixed(4)}`} delay={80} />
        <Stat label="Mean latency" value={t.mean_latency_ms == null ? "—" : `${Math.round(t.mean_latency_ms)} ms`} delay={120} />
        <Stat label="P95 latency" value={t.p95_latency_ms == null ? "—" : `${Math.round(t.p95_latency_ms)} ms`} delay={160} />
      </div>

      <div className="grid gap-4 lg:grid-cols-2">
        <ChartCard title="Requests" delay={200}>
          <ResponsiveContainer width="100%" height={170}>
            <AreaChart data={d.series} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
              <CartesianGrid stroke={HAIRLINE} vertical={false} />
              <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
              <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
              <Tooltip labelFormatter={(x) => hhmm(Number(x))} contentStyle={tooltipStyle} />
              <Area type="monotone" dataKey="requests" stroke={BLUE} strokeWidth={1.75} fill={BLUE} fillOpacity={0.08} isAnimationActive={false} />
              <Area type="monotone" dataKey="failures" stroke={DANGER} strokeWidth={1.25} fill={DANGER} fillOpacity={0.05} isAnimationActive={false} />
            </AreaChart>
          </ResponsiveContainer>
        </ChartCard>
        <ChartCard title="Spend (USD)" delay={240}>
          <ResponsiveContainer width="100%" height={170}>
            <AreaChart data={d.series} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
              <CartesianGrid stroke={HAIRLINE} vertical={false} />
              <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
              <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
              <Tooltip labelFormatter={(x) => hhmm(Number(x))} contentStyle={tooltipStyle} />
              <Area type="monotone" dataKey="spend" stroke={BLUE} strokeWidth={1.75} fill={BLUE} fillOpacity={0.08} isAnimationActive={false} />
            </AreaChart>
          </ResponsiveContainer>
        </ChartCard>
      </div>

      {/* the workhorse: the dimension-picker group-by table */}
      <GroupByTab orgId={orgId} window={window} />
    </div>
  );
}

/* ── The group-by workhorse (also the Models tab with a fixed dimension) ──── */

function GroupByTab({ orgId, window, fixedDimension }: {
  orgId: string; window: AnalyticsWindow; fixedDimension?: "model";
}) {
  const [dimension, setDimension] = useState<"model" | "provider" | "key">(fixedDimension ?? "model");
  const q = useQuery({
    queryKey: ["an-groupby", orgId, window, dimension],
    queryFn: () => analytics.groupBy(orgId, window, dimension),
  });
  // the key dimension renders labels + prefixes, never raw UUIDs
  const keyList = useQuery({
    queryKey: ["keys", orgId],
    queryFn: () => keys.list(orgId),
    enabled: dimension === "key",
  });
  const keyName = useMemo(() => {
    const m = new Map<string, string>();
    for (const k of keyList.data ?? []) m.set(k.id, `${k.label ?? "unlabeled"} · ${k.key_prefix}…`);
    return m;
  }, [keyList.data]);

  if (q.isLoading || !q.data) return <div className="h-24" aria-busy="true" />;

  return (
    <div className="space-y-3">
      {!fixedDimension && (
        <div className="flex items-center gap-2">
          <Label htmlFor="an-dim" className="text-xs uppercase tracking-[0.06em] text-ink-faint">Group by</Label>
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
      {q.data.length === 0 ? <Empty text="No traffic in this window." /> : (
        <RegistryTable head={
          <><Th>{fixedDimension ? "Model" : "Value"}</Th><Th className="text-right">Requests</Th><Th className="text-right">Success</Th><Th className="text-right">Tokens in/out</Th><Th className="text-right">Cost</Th><Th className="text-right">Mean</Th><Th className="text-right">P95</Th><Th>Last seen</Th></>
        }>
          {q.data.map((r: GroupRow) => (
            <tr key={r.value ?? "(none)"}>
              <Td><span className="font-data text-ink">
                {dimension === "key" && r.value ? (keyName.get(r.value) ?? `${r.value.slice(0, 8)}…`) : (r.value ?? "—")}
              </span></Td>
              <Td className="text-right font-data text-ink-soft">{r.requests}</Td>
              <Td className="text-right font-data">
                <span className={r.success_rate_pct != null && r.success_rate_pct < 99 ? "text-warn" : "text-ok"}>
                  {r.success_rate_pct == null ? "—" : `${r.success_rate_pct.toFixed(1)}%`}
                </span>
              </Td>
              <Td className="text-right font-data text-ink-soft">{r.prompt_tokens} / {r.completion_tokens}</Td>
              <Td className="text-right font-data text-ink">${Number(r.cost).toFixed(4)}</Td>
              <Td className="text-right font-data text-ink-soft">{r.mean_latency_ms == null ? "—" : `${Math.round(r.mean_latency_ms)} ms`}</Td>
              <Td className="text-right font-data text-ink-soft">{r.p95_latency_ms == null ? "—" : `${Math.round(r.p95_latency_ms)} ms`}</Td>
              <Td className="font-data text-xs text-ink-faint">{new Date(r.last_seen).toLocaleString()}</Td>
            </tr>
          ))}
        </RegistryTable>
      )}
    </div>
  );
}

/* ── Cache economics ──────────────────────────────────────────────────────── */

function CacheTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-cache", orgId, window],
    queryFn: () => analytics.cache(orgId, window),
  });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const d = q.data;
  if (d.hits + d.misses === 0) return <Empty text="No cache activity in this window — the semantic cache may not be enabled, or there was no traffic." />;

  const delta = d.hit_mean_latency_ms != null && d.miss_mean_latency_ms != null
    ? d.miss_mean_latency_ms - d.hit_mean_latency_ms : null;

  return (
    <div className="space-y-5">
      <div className="grid grid-cols-2 gap-4 lg:grid-cols-4">
        <Stat label="Hit rate" value={d.hit_rate_pct == null ? "—" : `${d.hit_rate_pct.toFixed(1)}%`} delay={0} />
        <Stat label="Hits / misses" value={`${d.hits} / ${d.misses}`} delay={40} />
        {/* the estimate-free number: the latency a hit saves */}
        <Stat label="Latency saved per hit" value={delta == null ? "—" : `${Math.round(delta)} ms`} delay={80} />
        {/* the Q3(a) ruling: NEVER unlabeled */}
        <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)" style={{ animationDelay: "120ms" }}>
          <div className="text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">Provider spend avoided</div>
          <div className="mt-1.5 flex items-baseline gap-1.5">
            <span className="font-data text-2xl font-semibold text-ink">~${Number(d.saved_estimate_usd).toFixed(4)}</span>
          </div>
          <p data-testid="cache-estimate-label" className="mt-1 text-[11px] text-ink-faint">
            estimated at current prices — hit tokens × today's registry rates
          </p>
        </div>
      </div>

      <ChartCard title="Hits vs misses" delay={160}>
        <ResponsiveContainer width="100%" height={180}>
          <LineChart data={d.series} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
            <CartesianGrid stroke={HAIRLINE} vertical={false} />
            <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
            <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
            <Tooltip labelFormatter={(x) => hhmm(Number(x))} contentStyle={tooltipStyle} />
            <Line type="monotone" dataKey="hits" stroke={OK} strokeWidth={1.75} dot={false} isAnimationActive={false} />
            <Line type="monotone" dataKey="misses" stroke={INK_SOFT} strokeWidth={1.25} dot={false} isAnimationActive={false} />
          </LineChart>
        </ResponsiveContainer>
      </ChartCard>
    </div>
  );
}

/* ── Errors ───────────────────────────────────────────────────────────────── */

function ErrorsTab({ orgId, window }: { orgId: string; window: AnalyticsWindow }) {
  const q = useQuery({
    queryKey: ["an-errors", orgId, window],
    queryFn: () => analytics.errors(orgId, window),
  });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const d = q.data;
  const totalFailures = d.by_type.reduce((a, b) => a + b.count, 0);
  if (totalFailures === 0) return <Empty text="No failures in this window — that's the good kind of empty. Pre-auth failures (bad keys) live in metrics and logs." />;

  return (
    <div className="space-y-5">
      <ChartCard title="Failures over time" delay={0}>
        <ResponsiveContainer width="100%" height={150}>
          <AreaChart data={d.series} margin={{ top: 6, right: 6, bottom: 0, left: -18 }}>
            <CartesianGrid stroke={HAIRLINE} vertical={false} />
            <XAxis dataKey="t" tickFormatter={hhmm} tick={axisTick} axisLine={false} tickLine={false} />
            <YAxis tick={axisTick} axisLine={false} tickLine={false} width={54} />
            <Tooltip labelFormatter={(x) => hhmm(Number(x))} contentStyle={tooltipStyle} />
            <Area type="monotone" dataKey="failures" stroke={DANGER} strokeWidth={1.5} fill={DANGER} fillOpacity={0.07} isAnimationActive={false} />
          </AreaChart>
        </ResponsiveContainer>
      </ChartCard>

      <div className="grid gap-4 lg:grid-cols-3">
        <BreakdownCard title="By error type" rows={d.by_type} delay={40} />
        <BreakdownCard title="By status" rows={d.by_status} delay={80} />
        <BreakdownCard title="By model" rows={d.by_model} delay={120} />
      </div>
    </div>
  );
}

function BreakdownCard({ title, rows, delay }: {
  title: string; rows: { key: string; count: number }[]; delay: number;
}) {
  const max = Math.max(1, ...rows.map((r) => r.count));
  return (
    <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)"
      style={{ animationDelay: `${delay}ms` }}>
      <div className="mb-3 text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">{title}</div>
      <div className="space-y-2">
        {rows.map((r) => (
          <div key={r.key} className="flex items-center gap-2">
            <span className="w-44 truncate font-data text-xs text-ink" title={r.key}>{r.key}</span>
            <div className="h-2 flex-1 overflow-hidden rounded-full bg-surface">
              <div className="h-full rounded-full bg-danger/60" style={{ width: `${(r.count / max) * 100}%` }} />
            </div>
            <span className="w-8 text-right font-data text-xs text-ink-soft">{r.count}</span>
          </div>
        ))}
      </div>
    </div>
  );
}

/* ── shared bits (the P4b instrument style) ───────────────────────────────── */

function Stat({ label, value, delay }: { label: string; value: string; delay: number }) {
  return (
    <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)"
      style={{ animationDelay: `${delay}ms` }}>
      <div className="text-xs font-medium uppercase tracking-[0.06em] text-ink-faint">{label}</div>
      <div className="mt-1.5 font-data text-2xl font-semibold text-ink">{value}</div>
    </div>
  );
}

function ChartCard({ title, children, delay }: { title: string; children: React.ReactNode; delay: number }) {
  return (
    <div className="animate-rise-in rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)"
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
  return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}
