import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { AlertTriangle, Check, CircleSlash, Info, Lock } from "lucide-react";
import { cn } from "@/lib/utils";
import { ms } from "@/lib/format";
import {
  guardrailHealth, headroom, lowHeadroom, LOW_HEADROOM_BELOW,
  type GuardrailHealthResponse, type GuardrailLatencyRow, type GuardrailRuleHealth,
} from "@/lib/guardrailHealth";

/**
 * Observe › Guardrail health (GR-7) — degraded-mode visibility, built to the approved prototype.
 *
 * The page's spine: OPEN AND CLOSED ARE NEVER ONE NUMBER. Failed-open means traffic proceeded
 * unchecked (amber — the silent hazard this page exists to make loud); failed-closed means
 * requests were blocked with {@code guardrail_unavailable} (blue — safe, visible, costly).
 * Nothing here sums the two: not the strip, not the cards, not the sparklines (the never-summed
 * pin). Three card stories render from real data: the storm predictor (p99 headroom against the
 * LIVE timeout budget, threshold visible), the MONITOR-open shadow-data gap, and the
 * fail-open-override risk receipt — rendered ONLY from {@code open_via_override}.
 *
 * Two scopes, labeled: counts are cluster-wide audit rows (exact — the write is sampling-exempt);
 * latency is this-instance. Two empty states, distinct: watched-and-clean vs nothing-to-watch.
 */

const OPEN_BAR = "#e8c98f";   // amber — failed open (the prototype's --open-line)
const CLOSED_BAR = "#b9c8f5"; // blue — failed closed

const RANGES: [number, string][] = [[24, "24 hours"], [48, "48 hours"], [168, "7 days"], [720, "30 days"]];

export default function GuardrailHealth() {
  const [hours, setHours] = useState(24);
  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["guardrail-health", { hours }],
    queryFn: () => guardrailHealth.get(hours),
    placeholderData: keepPreviousData,
  });
  const data = q.data;

  if (q.isError) return <QueryProblem title="Could not load guardrailhealth" onRetry={() => void q.refetch()} />;
  if (q.isLoading) return <QueryLoading label="Loading guardrailhealth..." />;

  return (
    <div className="mx-auto max-w-[860px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Guardrail health</span>
      </div>
      <div className="mb-1 flex items-baseline gap-2.5 flex-wrap">
        <PageTitle page="guardrail-health" className="text-[23px] font-semibold tracking-tight text-ink">Guardrail health</PageTitle>
        <span className="font-data text-[12px] text-ink-faint">
          GET /admin/ops/guardrails/health | last {windowLabel(hours)}
        </span>
      </div>
      <p className="mb-3 flex max-w-[72ch] items-start gap-1.5 text-[13.5px] leading-relaxed text-ink-soft">
        <Lock aria-hidden className="mt-0.5 size-3.5 flex-none opacity-60" />
        <span>Scope: global (operator) - which safety checks are degraded, in which direction,
        and how much headroom remains.</span>
      </p>

      <div className="mb-3 flex flex-wrap items-center gap-2">
        <div className="flex flex-wrap gap-1.5">
          {RANGES.map(([h, label]) => (
            <button key={h} onClick={() => setHours(h)}
              className={cn("rounded-full border px-2.5 py-1 text-[12px] font-medium transition-colors",
                hours === h ? "border-transparent bg-primary text-white"
                  : "border-hairline bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
              {label}
            </button>
          ))}
        </div>
        {data && (
          <span className="rounded-lg bg-surface px-2.5 py-1 text-[12px] text-ink-soft">
            {data.bucket_hours}h buckets
          </span>
        )}
        <span className="text-[12px] text-ink-faint">granularity server-computed from the range</span>
      </div>

      {data && <Strip data={data} />}

      {/* the page's spine, stated in its own banner */}
      <div className="mb-3 flex items-start gap-2.5 rounded-(--radius-control) bg-surface px-3.5 py-3 text-[12.5px] leading-relaxed text-ink-soft">
        <Info aria-hidden className="mt-0.5 size-4 flex-none opacity-70" />
        <p>
          <b>Open and closed are different incidents.</b> <em>Failed open</em> means traffic
          proceeded <em>unchecked</em> - the silent hazard this page exists to make loud.{" "}
          <em>Failed closed</em> means requests were blocked with{" "}
          <span className="font-data">guardrail_unavailable</span> - safe, visible to callers, and
          costly. The tag <span className="font-data">failed=open|closed</span> is the
          disambiguator; this page never sums the two into one number.
        </p>
      </div>

      {data && <Body data={data} />}
    </div>
  );
}

// ── the strip: split figures, with the scopes honesty in the same breath ─────────────

function Strip({ data }: { data: GuardrailHealthResponse }) {
  const s = data.summary;
  return (
    <div className="mb-3 flex flex-wrap items-center gap-x-4 gap-y-1.5 rounded-(--radius-control) bg-surface px-3.5 py-2.5 text-[12.5px] text-ink-soft">
      <span><b className="text-ink">{s.rules_enabled}</b> rules enabled{" "}
        <span className="text-ink-faint">({s.enforce} enforce | {s.monitor} monitor)</span></span>
      <span><b className="text-ink">{s.external_rules}</b> external</span>
      {/* the window's events, ALWAYS as the split — never one number */}
      <span data-testid="gh-strip-split">
        <b className="text-[#8a5300]">{s.events_open}</b> failed open |{" "}
        <b className="text-primary-deep">{s.events_closed}</b> failed closed in window
      </span>
      <span className="text-ink-faint">counts are exact (audit-backed), not sampled - cluster-wide</span>
    </div>
  );
}

// ── the body: degraded cards, healthy card, or one of the two distinct empty states ──

function Body({ data }: { data: GuardrailHealthResponse }) {
  // Degraded cards render from EVENTS, not from current enabled state: a rule disabled after
  // its incident must not hide its own in-window evidence. Healthy lists currently-enabled
  // rules only (a disabled rule isn't "healthy", it's off).
  const degraded = data.rules.filter(
    (r) => r.degradations.failed_open > 0 || r.degradations.failed_closed > 0);
  const healthy = data.rules.filter(
    (r) => r.enabled && r.degradations.failed_open === 0 && r.degradations.failed_closed === 0);
  const degradedPage=useCollection(degraded,r=>r.name);
  const latencyByName = new Map(data.latency.map((l) => [l.name, l]));

  if (degraded.length === 0) {
    // TWO silences, distinct (the N-2b lesson): watched-and-found-clean vs nothing-was-watched.
    if (data.summary.external_rules === 0) {
      return (
        <div data-testid="gh-empty-nothing"
          className="rounded-(--radius-card) border border-hairline bg-surface px-6 py-14 text-center">
          <CircleSlash aria-hidden className="mx-auto size-5 text-ink-faint" />
          <h3 className="mt-2 text-lg font-semibold text-ink">Nothing here can degrade yet</h3>
          <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">
            No external checks are configured and no in-process rule threw in this window. There is
            nothing to watch - which is different from "watched and found clean." Enable an external
            check and this page becomes its health surface.
          </p>
        </div>
      );
    }
    return (
      <>
        <div data-testid="gh-empty-clean"
          className="rounded-(--radius-card) border border-hairline bg-surface px-6 py-14 text-center">
          <Check aria-hidden className="mx-auto size-6 text-[#12855f]" />
          <h3 className="mt-2 text-lg font-semibold text-ink">No degradation in this window</h3>
          <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">
            Every enabled guardrail ran every time it was asked to. This is the good silence - and
            latency headroom stays visible below, so "healthy" never hides "about to storm."
          </p>
        </div>
        {/* clean is not blind: the external rules' headroom stays on screen */}
        {data.latency.length > 0 && (
          <section className="mt-3 rounded-(--radius-card) border border-hairline bg-ground p-4">
            <header className="mb-2 text-[14px] font-medium text-ink">Latency headroom</header>
            {data.latency.map((l) => <LatencyBlock key={l.name} row={l} />)}
          </section>
        )}
      </>
    );
  }

  return (
    <>
      <SectionLabel>Degraded in window</SectionLabel>
      <p className="text-xs text-ink-faint">Paging the complete configured-rule snapshot. Event counters cover the whole window.</p>
      <CollectionBrowser collection={degradedPage} label="degraded rules" />
      {degradedPage.visible.map((r) => (
        <RuleCard key={r.name} rule={r} latency={latencyByName.get(r.name)} bucketHours={data.bucket_hours} />
      ))}
      <SparkLegend />
      {healthy.length > 0 && <HealthyCard rules={healthy} latency={data.latency} />}
    </>
  );
}

function SectionLabel({ children }: { children: React.ReactNode }) {
  return (
    <div className="mt-5 mb-1.5 px-0.5 text-[11px] uppercase tracking-[0.03em] text-ink-faint">
      {children}
    </div>
  );
}

// ── one degraded rule's card: the split with meanings beside counts ──────────────────

function RuleCard({ rule, latency, bucketHours }: {
  rule: GuardrailRuleHealth; latency?: GuardrailLatencyRow; bucketHours: number;
}) {
  const d = rule.degradations;
  const receipt = d.open_via_override > 0;   // the receipt renders ONLY from via=override

  return (
    <section className="mt-3 rounded-(--radius-card) border border-hairline bg-ground p-4">
      <header className="flex flex-wrap items-center justify-between gap-2.5">
        <span className="text-[14px] font-medium text-ink">
          {rule.name}
          {rule.external && rule.name === "pii" && (
            <span className="ml-1.5 font-data text-[12px] font-normal text-ink-faint">presidio engine</span>
          )}
        </span>
        <span className="flex flex-wrap gap-1.5">
          <Chip cls={rule.mode === "enforce" ? "bg-primary-wash text-primary-deep" : "bg-surface-2 text-ink-soft"}>
            {rule.mode}
          </Chip>
          {rule.external && <Chip cls="bg-[#f2f0fb] text-[#4a3a9c]">external</Chip>}
          {rule.fail_open_on_error && (
            <Chip cls="bg-danger/10 text-danger">
              <AlertTriangle aria-hidden className="size-3" /> fail-open override ACTIVE
            </Chip>
          )}
        </span>
      </header>

      <div className="mt-2.5 flex flex-wrap gap-2">
        {/* failed OPEN — amber, the hazard */}
        <div className={cn("min-w-[190px] flex-1 rounded-(--radius-control) border border-[#e8c98f] bg-[#fbf0dc] px-3 py-2 text-[12px] text-[#8a5300]",
          d.failed_open === 0 && "opacity-45")}>
          <div className="font-data text-[17px] font-medium">{d.failed_open}</div>
          <div>failed <b>open</b>{receipt && <span className="opacity-80"> (by override)</span>}</div>
          <div className="mt-0.5 text-[11px] leading-snug opacity-85">{openMeaning(rule, receipt)}</div>
        </div>
        {/* failed CLOSED — blue, safe but costly */}
        <div className={cn("min-w-[190px] flex-1 rounded-(--radius-control) bg-[#eef2fe] px-3 py-2 text-[12px] text-[#2348c9]",
          d.failed_closed === 0 && "opacity-45")}>
          <div className="font-data text-[17px] font-medium">{d.failed_closed}</div>
          <div>failed <b>closed</b></div>
          <div className="mt-0.5 text-[11px] leading-snug opacity-85">{closedMeaning(rule)}</div>
        </div>
      </div>

      {latency && <LatencyBlock row={latency} />}

      <Sparkline rule={rule} bucketHours={bucketHours} />
    </section>
  );
}

function Chip({ cls, children }: { cls: string; children: React.ReactNode }) {
  return (
    <span className={cn("inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11px] font-medium", cls)}>
      {children}
    </span>
  );
}

/** The open box's meaning — the three stories, chosen from the data, never decoration. */
function openMeaning(rule: GuardrailRuleHealth, receipt: boolean): React.ReactNode {
  if (rule.degradations.failed_open === 0) return "no unchecked pass-throughs";
  if (receipt) {
    return (
      <>this ENFORCE rule passed traffic unchecked because{" "}
        <span className="font-data">fail_open_on_error=true</span> - the risk acceptance you
        configured, <em>exercised</em>. This is the receipt.</>
    );
  }
  if (rule.mode === "monitor") {
    return (
      <>traffic proceeded unchecked - and since this rule is in MONITOR for false-positive
        measurement, these requests are <em>missing from your shadow data</em>: the rollout metric
        is blind exactly where the check was down</>
    );
  }
  return "traffic proceeded unchecked - the silent hazard this page exists to make loud";
}

function closedMeaning(rule: GuardrailRuleHealth): string {
  if (rule.degradations.failed_closed > 0) {
    return "requests blocked with guardrail_unavailable - safety held; callers saw a retryable 503";
  }
  if (rule.fail_open_on_error) return "the override redirects every failure open";
  if (rule.mode === "monitor") return "monitor never blocks";
  return "no blocked requests";
}

// ── latency vs the LIVE budget, with the storm predictor (derived, threshold visible) ──

function LatencyBlock({ row }: { row: GuardrailLatencyRow }) {
  const h = headroom(row.p99_ms, row.timeout_ms);
  const storm = lowHeadroom(row.p99_ms, row.timeout_ms);
  return (
    <div className="mt-2.5" data-testid={`gh-latency-${row.name}`}>
      <div className="flex flex-wrap justify-between gap-2 text-[11px] text-ink-faint">
        <span>
          {row.name} | call latency vs timeout budget{" "}
          (<span className="font-data">timeout {ms(row.timeout_ms)}</span>)
          {/* the two-scopes honesty, rendered where the number is read */}
          <span className="ml-1.5 rounded bg-surface-2 px-1.5 py-px text-[10.5px]">this instance only</span>
        </span>
        <span className="font-data">
          {row.p50_ms == null
            ? "no calls on this instance yet"
            : <>p50 {ms(row.p50_ms)} | p99 {ms(row.p99_ms)}</>}
        </span>
      </div>
      {row.p99_ms != null && (
        <div className="mt-1 flex items-center gap-2.5 text-[11.5px]">
          <div className="relative h-2 flex-1 overflow-hidden rounded bg-surface-2">
            <div className="absolute inset-y-0 left-0 rounded"
              style={{ width: `${Math.min(100, (row.p50_ms! / row.timeout_ms) * 100)}%`,
                background: storm ? OPEN_BAR : CLOSED_BAR }} />
            <div className="absolute -inset-y-0.5 w-0.5 bg-ink-soft"
              style={{ left: `${Math.min(100, (row.p99_ms / row.timeout_ms) * 100)}%` }} />
          </div>
          <span className={cn("font-data", storm ? "text-[#8a5300]" : "text-ink-soft")}>
            {h != null ? `${Math.round(h * 100)}% headroom` : ""}
          </span>
        </div>
      )}
      {storm && (
        <div data-testid="gh-storm" className="mt-1 text-[11px] leading-snug text-[#8a5300]">
          p99 is inside {Math.round(LOW_HEADROOM_BELOW * 100)}% of the budget - the storm predictor:
          raise the budget, scale the check, or expect <em>failed closed</em> to climb
        </div>
      )}
    </div>
  );
}

// ── the sparkline: per-bucket bars, amber-open stacked over blue-closed — with the legend ──

function Sparkline({ rule, bucketHours }: { rule: GuardrailRuleHealth; bucketHours: number }) {
  const max = Math.max(1, ...rule.buckets.map((b) => b.failed_open + b.failed_closed));
  return (
    <div className="mt-2.5">
      <div aria-hidden className="flex h-[26px] items-end gap-0.5">
        {rule.buckets.map((b, i) => {
          const open = (b.failed_open / max) * 26;
          const closed = (b.failed_closed / max) * 26;
          return (
            <div key={i} className="flex w-[9px] flex-col justify-end" style={{ height: 26 }}>
              {/* stacked, never merged: amber above blue, each its own box */}
              <div style={{ height: Math.max(b.failed_open > 0 ? 2 : 0, open), background: OPEN_BAR }}
                className="rounded-t-sm" />
              <div style={{ height: Math.max(b.failed_closed > 0 ? 2 : 0, closed), background: CLOSED_BAR }}
                className={b.failed_open === 0 ? "rounded-t-sm" : ""} />
              {b.failed_open === 0 && b.failed_closed === 0 && (
                <div style={{ height: 3 }} className="rounded-t-sm bg-surface-2" />
              )}
            </div>
          );
        })}
      </div>
      <div className="mt-1 text-[10.5px] text-ink-faint">
        degradation events per {bucketHours}h bucket
      </div>
    </div>
  );
}

/** The explicit legend (approved note): the colors encode DIRECTION, not decoration. */
function SparkLegend() {
  return (
    <div data-testid="gh-spark-legend" className="mt-2 flex flex-wrap gap-x-4 gap-y-1 px-0.5 text-[11.5px]">
      <span className="inline-flex items-center gap-1.5">
        <span aria-hidden className="size-3 rounded-[3px]" style={{ background: OPEN_BAR }} />
        <span className="text-ink-soft">failed open (unchecked)</span>
      </span>
      <span className="inline-flex items-center gap-1.5">
        <span aria-hidden className="size-3 rounded-[3px]" style={{ background: CLOSED_BAR }} />
        <span className="text-ink-soft">failed closed (blocked, 503)</span>
      </span>
    </div>
  );
}

// ── the healthy card: observation, not guarantee ─────────────────────────────────────

function HealthyCard({ rules, latency }: { rules: GuardrailRuleHealth[]; latency: GuardrailLatencyRow[] }) {
  const names = rules.map((r) => r.name);
  const shown = names.slice(0, 4);
  const cleanExternal = new Set(rules.filter((r) => r.external).map((r) => r.name));
  const cleanLatency = latency.filter((l) => cleanExternal.has(l.name));
  return (
    <>
      <SectionLabel>Healthy</SectionLabel>
      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
        <header className="flex flex-wrap items-center justify-between gap-2.5">
          <span className="text-[14px] font-medium text-ink">
            {shown[0]}
            {names.length > 1 && (
              <span className="ml-1.5 text-[12px] font-normal text-ink-faint">
                | {shown.slice(1).join(" | ")}{names.length > 4 ? ` | ${names.length - 4} more` : ""}
              </span>
            )}
          </span>
          <Chip cls="bg-[#e6f4ee] text-[#12855f]">no degradation in window</Chip>
        </header>
        <p className="mt-2 text-[12px] leading-relaxed text-ink-soft">
          In-process rules can still degrade (a throwing rule is a degradation) - zero here is an
          observation over the window, not a structural guarantee. External rules with clean windows
          also list here, with their latency headroom kept visible.
        </p>
        {cleanLatency.map((l) => <LatencyBlock key={l.name} row={l} />)}
      </section>
    </>
  );
}

function windowLabel(hours: number): string {
  return hours < 48 ? `${hours}h` : `${Math.round(hours / 24)} days`;
}
