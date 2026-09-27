import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  control,
  type TenantRuleView,
  type TenantGuardrailWrite,
} from "@/lib/control";
import { Switch } from "@/components/ui/switch";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import { hierarchy } from "@/lib/hierarchy";
import TeamGuardrails from "@/pages/control/TeamGuardrails";
import { Lock } from "lucide-react";

/**
 * Control › Guardrails, the TENANT view (P5c). A TENANT_ADMIN sees their org's guardrails as a
 * RESTRICT-ONLY panel: the operator's baseline is the floor, and this org can only make a rule
 * STRICTER — never looser. That invariant is enforced server-side by the clamp
 * (GuardrailResolver); this page never renders a control that could loosen, so the UI can't lie
 * about what it's able to do (the project's no-lying-controls law, at facet granularity):
 *
 *  · a rule the operator globally ENFORCES → the enable Switch is forced on, monitor is disabled
 *    (you can't turn it off or downgrade it — only match or exceed it).
 *  · a numeric cap → you may only LOWER it; the input is bounded above by the operator's ceiling.
 *  · a rule the operator LOCKED → no controls at all, just the floor (the tenant row is inert).
 *  · a rule the operator opened (tenant_may_relax) → controls are free (even looser) — the
 *    operator explicitly delegated this one.
 *
 * PII action/types are operator-global in v1 (shown read-only); tenants adjust enabled/mode only.
 * Regex patterns stay gateway config. The "effective" badge is the truth: exactly what runs for
 * this org's requests.
 */

const GUARDS: Record<string, React.ReactNode> = {
  "allowed-models": <>A request asking for a <b>model you never approved</b>.</>,
  "max-messages": <>A conversation that <b>grows without end</b>.</>,
  "blocked-pattern": <>A prompt containing <b>phrases you've banned</b>.</>,
  "prompt-injection-heuristic": <>A prompt trying to <b>hijack the model's instructions</b>.</>,
  "pii": <><b>Emails, SSNs, card numbers</b> riding in prompts.</>,
  "secrets": <>Someone <b>pasting an API key or token</b> into a prompt.</>,
  "max-response-tokens": <>A request asking for an <b>enormous response</b>.</>,
  "response-blocked-pattern": <>A response containing <b>phrases you've banned</b>.</>,
  "response-pii": <>The model <b>echoing personal data</b> back out.</>,
};

export default function TenantGuardrails({ orgId }: { orgId: string }) {
  const qc = useQueryClient();
  const q = useQuery({
    queryKey: ["tenant-guardrails", orgId],
    queryFn: () => control.tenantGuardrails(orgId),
  });
  const [savedRule, setSavedRule] = useState<string | null>(null);
  const save = useMutation({
    mutationFn: ({ rule, write }: { rule: string; write: TenantGuardrailWrite }) =>
      control.updateTenantGuardrail(rule, orgId, write),
    onSuccess: (_r, { rule }) => {
      setSavedRule(rule);
      window.setTimeout(() => setSavedRule((s) => (s === rule ? null : s)), 1600);
      qc.invalidateQueries({ queryKey: ["tenant-guardrails", orgId] });
    },
  });
  if (q.isError) return <QueryProblem title="Could not load guardrails" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading guardrails..." />;

  const rules = [...q.data].sort((a, b) =>
    a.stage === b.stage ? a.order - b.order : a.stage === "input" ? -1 : 1,
  );
  const request = rules.filter((r) => r.stage === "input");
  const response = rules.filter((r) => r.stage === "output");
  const onSave = (rule: string, write: TenantGuardrailWrite) => save.mutate({ rule, write });

  return (
    <div className="mx-auto max-w-[720px] pb-16">
      <div>
        <PageTitle page="guardrails" className="text-2xl font-semibold tracking-tight text-ink">Your guardrails</PageTitle>
        <p className="mt-1 max-w-2xl text-sm leading-relaxed text-ink-soft">
          You start from your operator's baseline - the <b className="text-ink">floor</b> - and can
          only make a rule <b className="text-ink">stricter</b>, never looser. A rule the operator{" "}
          <b className="text-ink">enforces</b> you can match or exceed but not switch off; a rule
          they <b className="text-ink">locked</b> is fixed. The <b className="text-ink">effective</b>{" "}
          badge is exactly what runs for your requests. Changes take effect on the next request - no
          restart.
        </p>
      </div>

      {save.isError && <p role="alert" className="mt-4 rounded-(--radius-control) border border-danger/25 bg-danger/5 p-3 text-sm text-danger">Could not save this guardrail. {(save.error as Error).message}</p>}
      <Section title="Before the model">
        {request.map((r) => (
          <TenantCard key={r.rule} r={r} onSave={onSave} saved={savedRule === r.rule} />
        ))}
      </Section>
      <Section title="After the model">
        {response.map((r) => (
          <TenantCard key={r.rule} r={r} onSave={onSave} saved={savedRule === r.rule} />
        ))}
      </Section>
      <TeamSection orgId={orgId} />
    </div>
  );
}

function Section({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <div className="mt-8">
      <div className="mb-3 text-[10.5px] font-semibold uppercase tracking-[0.12em] text-ink-faint">
        {title}
      </div>
      <div className="space-y-3">{children}</div>
    </div>
  );
}

/* ── the tenant rule card ─────────────────────────────────────────────────── */

function TenantCard({ r, onSave, saved }: {
  r: TenantRuleView;
  onSave: (rule: string, write: TenantGuardrailWrite) => void;
  saved: boolean;
}) {
  const locked = r.tenant_policy === "locked";
  const relax = r.tenant_policy === "tenant_may_relax";
  const eff = r.effective;
  const ghost = !eff.enabled;

  // the clamp's shape, mirrored so the control can't offer a loosening move:
  //  tighten_only → enable is forced on when the floor is on; monitor is off-limits when the floor
  //  enforces. relax lifts both. locked disables everything.
  const enableForced = !relax && !locked && r.global.enabled;
  const monitorBlocked = !relax && !locked && r.global.mode === "enforce";
  const capCeiling = relax ? undefined : globalCap(r);

  const commit = (patch: Partial<TenantGuardrailWrite> & { param?: Record<string, unknown> }) =>
    onSave(r.rule, buildTenantWrite(r, patch));

  return (
    <div
      data-testid="tenant-rule"
      data-rule={r.rule}
      data-policy={r.tenant_policy}
      data-ghost={ghost || undefined}
      className={cn(
        "rounded-[14px] border bg-white px-5 py-4 transition-colors",
        ghost ? "border-dashed border-hairline opacity-70" : "border-hairline",
      )}
    >
      <div className="flex items-center gap-2">
        <span aria-hidden className={cn("size-2 flex-none rounded-full",
          ghost ? "bg-[#dfe2ea]"
            : eff.mode === "enforce" ? "bg-primary"
              : "bg-white shadow-[inset_0_0_0_1.5px_var(--color-primary)]")} />
        <span className={cn("text-[13px] font-semibold", ghost ? "text-ink-soft" : "text-ink")}>
          {r.rule}
        </span>
        {/* the effective badge — the truth of what runs for this org */}
        <span data-testid="effective-badge"
          className={cn("rounded-full px-2 py-0.5 text-[10px] font-semibold",
            ghost ? "bg-[#f2f3f6] text-ink-faint"
              : eff.mode === "enforce" ? "bg-primary text-white"
                : "border border-[var(--color-blue-soft)] bg-white text-primary-deep")}>
          {ghost ? "disabled" : eff.mode}
        </span>
        {locked && (
          <span data-testid="locked-badge"
            className="rounded-full border border-hairline bg-surface px-2 py-0.5 text-[10px] font-medium text-ink-faint">
            <Lock aria-hidden className="inline size-3" /> locked by operator
          </span>
        )}
        {relax && (
          <span data-testid="relax-badge"
            className="rounded-full border border-[var(--color-blue-soft)] bg-primary-wash px-2 py-0.5 text-[10px] font-medium text-primary-deep">
            operator-delegated
          </span>
        )}
        <span aria-live="polite" className="ml-auto text-[10px] font-medium text-[#0c8a67]">
          {saved ? "saved" : ""}
        </span>
      </div>

      <div className="mt-2 text-[12.5px] leading-snug text-ink-soft">
        {GUARDS[r.rule] ?? <>a class of unwanted request.</>}
      </div>

      {/* the floor line — the operator's baseline, always shown, never editable here */}
      <div data-testid="floor" className="mt-2.5 flex flex-wrap items-center gap-x-3 gap-y-1 font-data text-[11px] text-ink-faint">
        <span className="font-semibold uppercase tracking-[0.08em]">operator floor</span>
        <span>{r.global.enabled ? "on" : "off"}</span>
        <span>| {r.global.mode}</span>
        {floorParams(r).map(([k, v]) => (
          <span key={k}>| {k} {v}</span>
        ))}
      </div>

      {locked ? (
        <div className="mt-3 border-t border-hairline pt-3 text-[11.5px] text-ink-faint">
          Your operator has locked this rule - it runs exactly at the floor for every org.
        </div>
      ) : (
        <div className="mt-3 space-y-2 border-t border-hairline pt-3">
          <div className="flex items-center gap-3">
            <label className="flex items-center gap-2 text-[11.5px] text-ink-soft">
              <Switch
                checked={eff.enabled}
                disabled={enableForced}
                onCheckedChange={(on) => commit({ enabled: on })}
                aria-label={`${r.rule} enabled`}
              />
              enabled
              {enableForced && (
                <span className="text-[10px] text-ink-faint">- required by operator</span>
              )}
            </label>
            <div className="ml-auto inline-flex overflow-hidden rounded-lg border border-hairline">
              {(["monitor", "enforce"] as const).map((m) => {
                const blocked = m === "monitor" && monitorBlocked;
                return (
                  <button key={m} type="button" disabled={blocked}
                    onClick={() => commit({ mode: m })}
                    aria-pressed={eff.mode === m}
                    title={blocked ? "the operator enforces this rule - you can't downgrade it" : undefined}
                    className={cn("px-2.5 py-1 text-[11px] font-medium",
                      blocked && "cursor-not-allowed opacity-40",
                      eff.mode === m ? "bg-primary text-white" : "bg-white text-ink-soft hover:bg-surface")}>
                    {m}
                  </button>
                );
              })}
            </div>
          </div>
          <TenantParamControls r={r} capCeiling={capCeiling} relax={relax} commit={commit} />
        </div>
      )}
    </div>
  );
}

export type CommitFn = (patch: Partial<TenantGuardrailWrite> & { param?: Record<string, unknown> }) => void;

/** The tenant-editable params: numeric caps (clamp: only lower) and the allowed-models list
 *  (clamp: only narrow). PII action/types are operator-global in v1 — shown on the floor line only.
 *  EXPORTED as the decided-direction gate: params whose composition direction is undecided are
 *  NOT offered (the fall-through renders nothing), and the team page reuses exactly this gate
 *  rather than growing a second list of what is editable. Structural props: any row carrying
 *  rule + effective fits (the team view does). */
export function TenantParamControls({ r, capCeiling, relax, commit }: {
  r: Pick<TenantRuleView, "rule" | "effective">; capCeiling: number | undefined; relax: boolean; commit: CommitFn;
}) {
  if (r.rule === "max-messages" || r.rule === "max-response-tokens") {
    return (
      <CapInput
        label="max"
        value={Number(r.effective.params.max ?? 0)}
        ceiling={capCeiling}
        onCommit={(n) => commit({ param: { max: n } })}
      />
    );
  }
  if (r.rule === "allowed-models") {
    const models = Array.isArray(r.effective.params.models) ? (r.effective.params.models as string[]) : [];
    return (
      <ListInput
        label="models"
        value={models}
        onCommit={(list) => commit({ param: { models: list } })}
        placeholder="narrow to a subset..."
        hint={relax ? undefined : "you can only narrow the operator's list"}
      />
    );
  }
  return null;
}

function CapInput({ label, value, ceiling, onCommit }: {
  label: string; value: number; ceiling?: number; onCommit: (n: number) => void;
}) {
  const [text, setText] = useState(String(value));
  const commit = () => {
    const n = Number(text);
    if (Number.isNaN(n)) return;
    let clamped = Math.max(0, Math.round(n));
    if (ceiling !== undefined) clamped = Math.min(ceiling, clamped);
    if (clamped !== value) onCommit(clamped);
    setText(String(clamped));
  };
  return (
    <label className="flex items-center gap-2 text-[11.5px] text-ink-soft">
      {label}
      <Input value={text} inputMode="numeric" onChange={(e) => setText(e.target.value)}
        onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
        className="h-7 w-24 font-data text-xs" aria-label={`${label} cap`} />
      {ceiling !== undefined && (
        <span className="text-[10px] text-ink-faint">≤ {ceiling} (floor)</span>
      )}
    </label>
  );
}

function ListInput({ label, value, onCommit, placeholder, hint }: {
  label: string; value: string[]; onCommit: (list: string[]) => void; placeholder?: string; hint?: string;
}) {
  const [text, setText] = useState(value.join(", "));
  const commit = () => {
    const list = text.split(",").map((s) => s.trim()).filter(Boolean);
    if (list.join("") !== value.join("")) onCommit(list);
  };
  return (
    <label className="flex items-center gap-2 text-[11.5px] text-ink-soft">
      {label}
      <Input value={text} onChange={(e) => setText(e.target.value)} placeholder={placeholder}
        onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
        className="h-7 flex-1 font-data text-xs" aria-label={`${label} list`} />
      {hint && <span className="whitespace-nowrap text-[10px] text-ink-faint">{hint}</span>}
    </label>
  );
}

/* ── write assembly ───────────────────────────────────────────────────────── */

/** The operator's numeric ceiling for a cap rule (the tenant can only go lower). */
function globalCap(r: TenantRuleView): number | undefined {
  if (r.rule !== "max-messages" && r.rule !== "max-response-tokens") return undefined;
  const g = r.global.params.max;
  return typeof g === "number" ? g : undefined;
}

/** The floor params to display per rule (read-only context). */
function floorParams(r: TenantRuleView): [string, string][] {
  const p = r.global.params;
  const out: [string, string][] = [];
  if (typeof p.max === "number") out.push(["max", String(p.max)]);
  if (Array.isArray(p.models)) out.push(["models", p.models.length ? (p.models as string[]).join("|") : "all"]);
  if (typeof p.action === "string") out.push(["action", p.action]);
  if (Array.isArray(p.types) && p.types.length) out.push(["pii", (p.types as string[]).join("|")]);
  return out;
}

/** Build the full tenant write from the rule's current effective state + a facet patch. Only the
 *  clampable params (caps / allowed-models) ride along; enabled/mode always do. */
function buildTenantWrite(
  r: TenantRuleView,
  patch: Partial<TenantGuardrailWrite> & { param?: Record<string, unknown> },
): TenantGuardrailWrite {
  const params: Record<string, unknown> = {};
  if (r.rule === "max-messages" || r.rule === "max-response-tokens") {
    if (r.effective.params.max !== undefined) params.max = r.effective.params.max;
  }
  if (r.rule === "allowed-models") {
    if (Array.isArray(r.effective.params.models)) params.models = r.effective.params.models;
  }
  Object.assign(params, patch.param ?? {});
  return {
    enabled: patch.enabled ?? r.effective.enabled,
    mode: patch.mode ?? r.effective.mode,
    params,
  };
}

/** The team drill: pick one of the organisation's workspaces and see (and tighten) its
 *  three-level guardrails - the same place the tenant manages the rest of its boundary. */
function TeamSection({ orgId }: { orgId: string }) {
  const [selected, setSelected] = useState<string>("");
  const appsQ = useQuery({
    queryKey: ["tenant-guardrail-apps", orgId],
    queryFn: () => hierarchy.apps(orgId, { size: 100 }),
  });
  const apps = appsQ.data?.items ?? [];
  if (apps.length === 0) return null;
  const chosen = apps.find((a) => a.id === selected);
  return (
    <div className="mt-10 space-y-3" data-testid="team-guardrails-section">
      <div>
        <h2 className="text-lg font-semibold tracking-tight text-ink">Team guardrails</h2>
        <p className="text-sm text-ink-soft">
          Each team starts from the effective values above and may only tighten them.
        </p>
      </div>
      <select aria-label="Team" value={selected}
        className="rounded-control border border-hairline bg-surface px-2 py-1.5 text-[13px]"
        onChange={(e) => setSelected(e.target.value)}>
        <option value="">choose a team</option>
        {apps.map((a) => <option key={a.id} value={a.id}>{a.name}</option>)}
      </select>
      {chosen && <TeamGuardrails workspaceId={chosen.id} workspaceName={chosen.name} />}
    </div>
  );
}
