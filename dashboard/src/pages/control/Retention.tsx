import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Lock } from "lucide-react";
import { orgs, type RetentionEffective } from "@/lib/orgs";
import { ApiError } from "@/lib/api";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import { useAuth } from "@/auth/AuthContext";

/**
 * Control › Data retention (retention-b2; layout authority:
 * design-prototypes/retention-b-tenant-prototype.html with the three approved deltas). One
 * control, three disclosures: the tenant sets ONE number; everything else is shown, not offered.
 *
 * The four rulings, as rendered:
 *  · EFFECTIVE FROM THE SERVER, never recomputed — the cap has three states (bites / slack /
 *    uncapped) and this page cannot tell them apart except by what the wire says; there is no
 *    client-side min() anywhere (the two-effectives law).
 *  · ONE ROW PER KNOB, always — flags and check-failures render separately even when their
 *    values coincide; a coincidence of values is not a shared meaning.
 *  · THE FLOOR (and ceiling) ARE THE SERVER'S — a below-floor or above-ceiling save ISSUES the
 *    PUT and renders the server's own rejection with the prior value intact. The page may hint
 *    the range; it never adjudicates. If it pre-validated, the server's path would go
 *    unexercised and the two rules could drift silently.
 *  · DEFAULTED-VS-SET disclosed — a tenant on the default is told so, not shown a fabricated
 *    chosen value.
 *
 * Operator rows carry ZERO edit affordances (M-LYING-TOGGLE's target): a control that cannot
 * work must not exist. The foot explains WHY guardrail windows aren't tenant-settable.
 */

export default function ControlRetention() {
  const { me } = useAuth();
  const orgId = me?.orgId;
  if (!orgId) {
    // D1 cosmetic: the nav hides this page for accounts without an org; this is defense-in-depth.
    return <div className="mx-auto max-w-[660px] pt-10 text-[13px] text-ink-soft">
      Data retention is an organization-scoped page.</div>;
  }
  return <RetentionPage orgId={orgId} />;
}

function RetentionPage({ orgId }: { orgId: string }) {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ["retention-effective", orgId],
    queryFn: () => orgs.retentionEffective(orgId) });
  const [input, setInput] = useState<string | null>(null);   // null = not yet touched
  const [serverError, setServerError] = useState<string | null>(null);
  const save = useMutation({
    // THE SERVER ADJUDICATES: the PUT is issued whatever the value — a rejection comes back as
    // the server's own message, and the stored value is untouched (the pin's target).
    mutationFn: (days: number) => orgs.updateRetention(orgId, days),
    onSuccess: () => {
      setServerError(null);
      qc.invalidateQueries({ queryKey: ["retention-effective", orgId] });
    },
    onError: (e) => setServerError(e instanceof ApiError ? e.message : String(e)),
  });

  if (q.isError) return <QueryProblem title="Could not load retention" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading retention..." />;
  const r: RetentionEffective = q.data;
  const shown = input ?? String(r.days);

  return (
    <div className="mx-auto max-w-[660px] pb-16">
      <PageTitle page="retention" className="text-[20px] font-medium tracking-tight text-ink">Data retention</PageTitle>
      <p className="mt-1 text-[13px] text-ink-soft">
        Scope: your organization | what's kept, for how long, and who decides
      </p>

      {/* ── the one control ── */}
      <section className="mt-5 rounded-[12px] border border-hairline px-4.5 py-4">
        <div className="text-[13.5px] font-medium text-ink">How long we keep your operational records</div>
        <p className="mt-0.5 text-[12.5px] leading-relaxed text-ink-soft">
          Your request history and spend rollups. Longer means richer dashboards; shorter means
          less of your data sitting here. This is the one window you control.
        </p>
        <div className="mt-3 flex flex-wrap items-center gap-2.5">
          <Input value={shown} inputMode="numeric" aria-label="Retention days"
            onChange={(e) => setInput(e.target.value)}
            className={cn("h-8 w-28 font-data text-[13px]", serverError && "border-[#e9b4b4] bg-[#fffafa]")} />
          <span className="text-[13px] text-ink-soft">days</span>
          <button type="button" data-testid="retention-save" disabled={save.isPending}
            onClick={() => save.mutate(Number(shown))}
            className="rounded-(--radius-control) bg-primary px-4 py-1.5 text-[12.5px] font-medium text-white">
            Save
          </button>
          <span className="text-[11.5px] text-ink-faint" data-testid="retention-hint">
            {r.defaulted
              ? `${r.days} days - the default; you haven't set one`
              : `currently ${r.days} days`}
          </span>
        </div>
        {/* the range HINT — informative only; the server adjudicates (ruling 3) */}
        <div className="mt-2 text-[11.5px] text-ink-faint">
          Between {r.floor} and {r.max.toLocaleString()} days - below {r.floor} the dashboards you
          rely on would have nothing to show; above {r.max.toLocaleString()} is more of your data
          than the operator holds.
        </div>
        {serverError && (
          <div data-testid="retention-error"
            className="mt-2.5 rounded-(--radius-control) bg-[#fcebeb] px-3 py-2 text-[12.5px] leading-relaxed text-[#791f1f]">
            <b className="font-medium">Not saved.</b> {serverError} Your retention is still{" "}
            {r.days} days.
          </div>
        )}
      </section>

      {/* ── what that means, record by record ── */}
      <SectionTitle>What that means, record by record</SectionTitle>
      <div className="overflow-hidden rounded-[12px] border border-hairline">
        <Row name="Spend rollups" sub="what your budget dashboards read"
          value={`${r.spend_rollups_days} days`} />
        <Row name="Routing decisions" sub="which model was chosen, and why - read by the learning views"
          value={`${r.routing_decisions.days} days`} warn={r.routing_decisions.capped}>
          {/* the cap note renders ONLY when the cap bites — uncapped and slack stay silent */}
          {r.routing_decisions.capped && (
            <div data-testid="cap-note"
              className="col-span-full mt-1.5 rounded-(--radius-control) bg-[#fbf0dc] px-2.5 py-2 text-[12px] leading-relaxed text-[#8a5300]">
              Your provider caps this one at <b className="font-medium">{r.routing_decisions.cap_days} days</b>{" "}
              for everyone, so it stays at {r.routing_decisions.days} even though{" "}
              {r.defaulted ? `your window is ${r.days} (the default)` : `you've set ${r.days}`}.
              Effective, not configured - we show you what's actually kept.
            </div>
          )}
        </Row>
      </div>

      {/* ── operator-set: disclosed, never offered ── */}
      <SectionTitle>Set by your provider - you can't change these</SectionTitle>
      <div data-testid="operator-rows" className="overflow-hidden rounded-[12px] border border-hairline">
        <Row locked name="Billing & usage records"
          sub="the record behind your invoices - kept long by policy, not preference"
          value={`${r.operator.usage_events_days} days`} />
        <Row locked name="Guardrail evidence - blocks & redactions"
          sub={'every request blocked and every piece of personal data masked; the compliance trail ("show me every redaction last month")'}
          value={`${r.operator.guardrail_compliance_days} days`} />
        {/* ONE ROW PER KNOB, always — even when the values coincide */}
        <Row locked name="Guardrail monitor flags"
          sub="monitor-mode observations - the evidence behind rollout decisions"
          value={`${r.operator.guardrail_flag_days} days`} />
        <Row locked name="Guardrail check failures"
          sub="times a safety check couldn't run (degraded) - read by the health page"
          value={`${r.operator.guardrail_degraded_days} days`} />
      </div>

      <p className="mt-3.5 text-[12px] leading-relaxed text-ink-soft">
        Guardrail records are the operator's safety trail about traffic on this gateway, so their
        windows aren't tenant-settable - shortening them would erase evidence about your own
        blocked and flagged requests. They're listed here so you know exactly what exists and for
        how long.
      </p>
      <p className="mt-3 text-[11.5px] text-ink-faint">
        Deletion runs nightly; a record may outlive its window by up to a day before the sweep
        reaches it.
      </p>
    </div>
  );
}

function SectionTitle({ children }: { children: React.ReactNode }) {
  return (
    <div className="mt-6 mb-1.5 px-0.5 text-[11px] uppercase tracking-[0.04em] text-ink-faint">
      {children}
    </div>
  );
}

/** One disclosure row. Locked rows carry the operator chip and — by construction — no controls. */
function Row({ name, sub, value, warn, locked, children }: {
  name: string; sub: string; value: string; warn?: boolean; locked?: boolean;
  children?: React.ReactNode;
}) {
  return (
    <div className="grid grid-cols-[1fr_100px] items-center gap-2.5 border-t border-hairline px-3.5 py-2.5 first:border-t-0">
      <div>
        <div className={cn("text-[13px]", locked ? "text-ink-soft" : "text-ink")}>
          {name}
          {locked && (
            <span className="ml-1.5 inline-flex items-center gap-1 rounded-[5px] bg-[#f2f0fb] px-1.5 py-px align-[1px] text-[9.5px] text-[#4a3a9c]">
              <Lock aria-hidden className="size-2.5" /> operator
            </span>
          )}
        </div>
        <div className="mt-px text-[11.5px] leading-snug text-ink-faint">{sub}</div>
      </div>
      <div className={cn("text-right font-data text-[13px]", warn ? "text-[#8a5300]" : "text-ink")}>
        {value}
      </div>
      {children}
    </div>
  );
}
