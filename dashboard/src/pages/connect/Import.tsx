import { LocalReview } from "@/components/workspace/LocalReview";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useRef, useState } from "react";
import { Link } from "react-router-dom";
import { AuroraWash } from "@/components/AuroraWash";
import { api } from "@/lib/api";
import {
  ImportParseError, runImport,
  type ImportPlan, type ImportResponse, type PlanEntry,
} from "@/lib/importer";
import { cn } from "@/lib/utils";
import { NarrowingChip } from "@/components/registry/NarrowingChip";
import { AlertTriangle, Check, Pencil, Plus, X } from "lucide-react";

/**
 * Connect › Import — the wizard over C1's proven pipeline (the approved reference:
 * design-prototypes/import-wizard.html; where prose and pixels disagree, the prototype wins).
 *
 * The DESIGN.md ruling this page carries: Import is the sanctioned moment-exception to the
 * density law — an onboarding beat (a registry materializing from one file), so the HEADER
 * borrows the moment vocabulary (the AuroraField strip: light, masked to dissolve before the
 * plan) and the step-3 payoff reuses AuroraWash verbatim. The plan card itself stays clean
 * white: theater in the light, truth in the data.
 *
 * The server is the sole validator (C1). Client-side gating is parse-only, and only for
 * JSON ('{'-leading content); YAML submits and renders the server's own unparseable message.
 */

type Step = 1 | 2 | 3;

interface Source { name: string; format: "JSON" | "YAML"; entries: number }

export default function Import() {
  const [step, setStep] = useState<Step>(1);
  const [raw, setRaw] = useState("");
  const [source, setSource] = useState<Source | null>(null);
  const [plan, setPlan] = useState<ImportPlan | null>(null);
  const [planVersion, setPlanVersion] = useState<number | null>(null);
  const [applied, setApplied] = useState<ImportResponse | null>(null);
  const [stepOneError, setStepOneError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const fileRef = useRef<HTMLInputElement>(null);
  const fileName = useRef<string | null>(null);

  const sniffFormat = (s: string): "JSON" | "YAML" => (s.trimStart().startsWith("{") ? "JSON" : "YAML");

  async function check(content: string) {
    setStepOneError(null);
    // parse-only client gate, JSON only — the server is the sole validator of substance
    if (sniffFormat(content) === "JSON") {
      try {
        JSON.parse(content);
      } catch (e) {
        setStepOneError(`This isn't valid JSON: ${(e as Error).message}`);
        return;
      }
    }
    setBusy(true);
    try {
      const res = await runImport(content, true);
      setPlan(res.plan);
      setPlanVersion(res.registry_version);
      setSource({
        name: fileName.current ?? "pasted config",
        format: sniffFormat(content),
        entries: res.plan.entries.length,
      });
      setStep(2);
    } catch (e) {
      // a parse-level 400: the server's own message IS the malformed-YAML experience
      setStepOneError(e instanceof ImportParseError ? e.message : "Import check failed - try again.");
    } finally {
      setBusy(false);
    }
  }

  async function apply() {
    if (!plan || plan.errors > 0 || plan.entries.some(e => e.action === "ERROR") || plan.creates + plan.updates === 0) return;
    setBusy(true);
    try {
      const res = await runImport(raw, false);
      if (res.applied) {
        setApplied(res);
        setStep(3);
      } else {
        // C1's honesty: apply-time errors (concurrency) come back AS a plan — re-render it
        setPlan(res.plan);
        setPlanVersion(res.registry_version);
        setStep(2);
      }
    } catch (e) {
      setStepOneError(e instanceof ImportParseError ? e.message : "Apply failed - try again.");
      setStep(1);
    } finally {
      setBusy(false);
    }
  }

  async function exportCurrent() {
    const doc = await api<unknown>("/admin/registry/export");
    download("registry-export.json", JSON.stringify(doc, null, 2));
  }

  return (
    <div className="relative min-h-full overflow-hidden rounded-2xl px-3 pb-16 pt-0 sm:px-6 sm:pb-24">
      <AuroraField />

      <div className="relative mx-auto max-w-[980px]">
        {/* ── toolbar ── */}
        <div className="flex flex-wrap items-end justify-between gap-4 pb-2 pt-6">
          <div>
            <PageTitle page="import" className="text-[26px] font-semibold tracking-[-0.02em] text-ink">Import</PageTitle>
            <p className="mt-1 max-w-[62ch] text-[13.5px] text-ink-soft">
              Providers and models from one file - reviewed line by line before anything applies.
            </p>
          </div>
          <div className="flex flex-wrap gap-2.5">
            <GlassButton asChild>
              <a href="/import-template.yaml" download>Download template</a>
            </GlassButton>
            <GlassButton onClick={exportCurrent}>Export current</GlassButton>
          </div>
        </div>

        {/* ── the progress rail ── */}
        <Rail step={step} />

        {step === 1 && (
          <StepProvide raw={raw} setRaw={setRaw} error={stepOneError} busy={busy}
            onFile={(name, content) => { fileName.current = name; setRaw(content); }}
            onCheck={() => check(raw)} fileRef={fileRef} />
        )}

        {step === 2 && plan && source && (
          <StepReview plan={plan} source={source} busy={busy}
            onChangeFile={() => setStep(1)}
            onRecheck={() => check(raw)}
            onApply={apply} />
        )}

        {step === 3 && applied && (
          <StepDone res={applied} />
        )}

        {/* the plan's version anchor, quiet (dev/debug affordance, not chrome) */}
        {step === 2 && planVersion != null && (
          <p className="mt-4 text-right font-data text-[10.5px] text-ink-faint">
            plan computed against registry v{planVersion}
          </p>
        )}
      </div>
    </div>
  );
}

/* ── the aurora header field (the ruled moment-exception's light) ──────────── */

function AuroraField() {
  return (
    <div aria-hidden className="pointer-events-none absolute inset-x-0 top-0 h-[260px]"
      style={{
        maskImage: "linear-gradient(#000 25%, transparent 92%)",
        WebkitMaskImage: "linear-gradient(#000 25%, transparent 92%)",
      }}>
      <span className="aurora-blob absolute -left-20 -top-[140px] h-[300px] w-[480px] rounded-full opacity-[.22]"
        style={{ background: "var(--color-aurora-sky)", filter: "blur(90px)",
          animation: "aurora-drift-a 26s ease-in-out infinite" }} />
      <span className="aurora-blob absolute -top-40 left-[34%] h-[280px] w-[420px] rounded-full opacity-[.15]"
        style={{ background: "var(--color-aurora-mint)", filter: "blur(90px)",
          animation: "aurora-drift-b 32s ease-in-out infinite" }} />
      <span className="aurora-blob absolute -right-[120px] -top-[130px] h-[320px] w-[520px] rounded-full opacity-[.14]"
        style={{ background: "var(--color-aurora-violet)", filter: "blur(90px)",
          animation: "aurora-drift-a 38s ease-in-out infinite reverse" }} />
    </div>
  );
}

/* ── the rail ─────────────────────────────────────────────────────────────── */

function Rail({ step }: { step: Step }) {
  const nodes: { n: number; label: string }[] = [
    { n: 1, label: "Provide a file" }, { n: 2, label: "Review the plan" }, { n: 3, label: "Apply" },
  ];
  return (
    <div className="mb-6 mt-6 flex flex-col items-start gap-2 sm:flex-row sm:items-center sm:gap-0">
      {nodes.map((node, i) => {
        const done = step > node.n;
        const on = step === node.n;
        return (
          <span key={node.n} className="contents">
            {i > 0 && (
              <span className="relative mx-3.5 hidden h-0.5 flex-1 overflow-hidden rounded-full bg-hairline sm:block">
                {step > i && <span className="absolute inset-0"
                  style={{ background: "linear-gradient(90deg, var(--color-aurora-mint), var(--color-primary))" }} />}
              </span>
            )}
            <span className={cn("flex items-center gap-2 whitespace-nowrap text-[12.5px]",
              done ? "text-ink-soft" : on ? "font-semibold text-primary-deep" : "text-ink-faint")}>
              <span className={cn(
                "inline-flex size-6 items-center justify-center rounded-full text-[11px] font-semibold",
                done ? "text-white" : on ? "text-white" : "border-[1.5px] border-hairline bg-white text-ink-faint")}
                style={done
                  ? { background: "linear-gradient(135deg, var(--color-aurora-mint), #3fd4ab)" }
                  : on
                  ? { background: "linear-gradient(135deg, var(--color-primary), var(--color-aurora-violet))",
                      boxShadow: "0 4px 14px -4px rgb(53 101 240 / .55)" }
                  : undefined}>
                {done ? <Check aria-hidden className="size-3.5" /> : node.n}
              </span>
              {node.label}
            </span>
          </span>
        );
      })}
    </div>
  );
}

/* ── step 1: provide ──────────────────────────────────────────────────────── */

function StepProvide({ raw, setRaw, error, busy, onFile, onCheck, fileRef }: {
  raw: string; setRaw: (s: string) => void; error: string | null; busy: boolean;
  onFile: (name: string, content: string) => void; onCheck: () => void;
  fileRef: React.RefObject<HTMLInputElement | null>;
}) {
  return (
    <div className="rounded-[14px] border border-hairline bg-white/70 p-6 shadow-(--shadow-card) backdrop-blur-lg">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="max-w-[58ch] text-sm text-ink-soft">
          Upload a config file or paste it below - JSON or YAML, the API's own shapes.
        </p>
        <GlassButton onClick={() => fileRef.current?.click()}>Choose file...</GlassButton>
        <input ref={fileRef} type="file" accept=".json,.yaml,.yml,.txt" className="hidden"
          data-testid="import-file"
          onChange={async (e) => {
            const f = e.target.files?.[0];
            if (f) onFile(f.name, await f.text());
          }} />
      </div>
      <ul data-testid="import-scope" className="mt-3 space-y-1 text-[12px] leading-relaxed text-ink-soft">
        <li>
          <b className="font-medium text-ink">Covers providers and models</b> - the registry the
          router picks from. Two top-level keys, <code className="font-data">providers</code> and{" "}
          <code className="font-data">models</code>.
        </li>
        <li>
          <b className="font-medium text-ink">Does not cover organizations, apps, users or API
          keys.</b> Those are created under Admin and Connect, one at a time; there is no bulk
          import for them.
        </li>
        <li>
          <b className="font-medium text-ink">Never deletes.</b> An import creates and updates. A
          row absent from your file is left exactly as it is, so this file is not a desired-state
          declaration and pruning is always a deliberate act elsewhere.
        </li>
        <li>
          <b className="font-medium text-ink">All or nothing.</b> One error entry and the whole
          import applies nothing - you get the plan back to fix, with the registry untouched.
        </li>
        <li>
          <b className="font-medium text-ink">Secrets are references, never values.</b>{" "}
          <code className="font-data">credential_ref: env:YOUR_VAR</code>. An export redacts header
          values for the same reason, so an exported file that carried one cannot be re-imported
          without re-entering it.
        </li>
      </ul>

      <textarea
        value={raw}
        onChange={(e) => setRaw(e.target.value)}
        spellCheck={false}
        placeholder={"providers:\n  - name: openai\n    adapter_type: openai\n    enabled: true\nmodels:\n  - provider_name: openai\n    model_id: gpt-4o\n    ..."}
        className="mt-4 h-64 w-full resize-y rounded-(--radius-control) border border-hairline bg-ground p-3 font-data text-xs leading-relaxed text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40"
        aria-label="Config file content" />
      {error && (
        <p data-testid="step1-error" className="mt-3 rounded-(--radius-control) bg-danger/10 px-3 py-2 text-[12.5px] font-medium text-[#c4373d]">
          {error}
        </p>
      )}
      <div className="mt-4 flex justify-end">
        <button onClick={onCheck} disabled={busy || raw.trim() === ""}
          className="rounded-[11px] px-5 py-2 text-sm font-semibold text-white disabled:opacity-60"
          style={{ background: "linear-gradient(135deg, var(--color-primary), var(--color-aurora-violet))" }}>
          {busy ? "Checking..." : "Check file"}
        </button>
      </div>
    </div>
  );
}

/* ── step 2: the plan ─────────────────────────────────────────────────────── */

function StepReview({ plan, source, busy, onChangeFile, onRecheck, onApply }: {
  plan: ImportPlan; source: Source; busy: boolean;
  onChangeFile: () => void; onRecheck: () => void; onApply: () => void;
}) {
  const changes = plan.creates + plan.updates;
  const applyDisabled = plan.errors > 0 || plan.entries.some(e => e.action === "ERROR") || changes === 0;
  // N-2b: entries whose successor edge narrows capability — surfaced at the Apply gate.
  const narrowing = plan.entries.filter((e) => (e.warnings ?? []).length > 0).length;

  return (
    <>
      {/* source summary */}
      <div className="mb-5 flex items-center gap-2.5 rounded-xl border border-hairline bg-white/70 px-4 py-2.5 text-[13px] text-ink-soft shadow-(--shadow-card) backdrop-blur-lg">
        <b className="font-medium text-ink">{source.name}</b> | {source.entries} entries | {source.format}
        <button onClick={onChangeFile} className="ml-auto text-[12.5px] font-medium text-primary-deep">
          Change file
        </button>
      </div>

      {/* the plan bar — the file's fingerprint at a glance */}
      <div className="animate-rise-in mb-6 mt-2.5">
        <span className="text-[10.5px] font-semibold uppercase tracking-[0.1em] text-ink-faint">The plan</span>
        <PlanBar plan={plan} />
        <div className="mt-3 flex flex-wrap items-center gap-x-5 gap-y-1 text-[12.5px] text-ink-soft">
          <LegendCount color="var(--color-ok)" n={plan.creates} label="create" />
          <LegendCount color="var(--color-primary)" n={plan.updates} label="update" />
          <LegendCount color="#dfe2ea" n={plan.unchanged} label="unchanged" />
          <LegendCount color="var(--color-danger)" n={plan.errors} label="error" />
        </div>
        {/* the no-delete truth line — where a decK-trained eye parks */}
        <p data-testid="no-delete-line" className="mt-2 text-[12.5px] text-ink-soft">
          Imports create and update - they never delete. Remove models from the Models page.
        </p>
      </div>

      {/* the review card */}
      <div className="animate-rise-in overflow-hidden rounded-[14px] border border-hairline bg-ground shadow-(--shadow-card)">
        <LocalReview rows={plan.entries} label="import entries" describe={e => ({ id: `${e.kind}:${e.key}`, text: `${e.kind} ${e.key} ${e.action} ${e.message ?? ""}`, entity: e.kind, operation: e.action, blocking: e.action === "ERROR" })}>{e => <PlanRow entry={e} />}</LocalReview>
      </div>

      {/* the floating glass dock */}
      <div className="fixed inset-x-6 bottom-5 z-10 mx-auto flex max-w-[980px] items-center gap-4 rounded-2xl border border-[rgb(233_235_240/.9)] bg-white/70 py-3 pl-5 pr-4 shadow-[0_2px_6px_rgb(20_24_60/.05),0_24px_60px_-24px_rgb(40_50_120/.35)] backdrop-blur-xl lg:left-[calc(240px+2rem)]">
        <span className="text-[12.5px] text-ink-soft">
          {plan.errors > 0 ? (
            <><b className="font-semibold text-[#c4373d]">{plan.errors} error{plan.errors === 1 ? "" : "s"}</b>
              {" "}- imports apply all-or-nothing; fix the file and re-check.</>
          ) : changes === 0 ? (
            <>Everything matches - nothing to apply.</>
          ) : (
            <><b className="font-medium text-ink">{changes} change{changes === 1 ? "" : "s"} ready</b>
              {" "}- {plan.creates} create | {plan.updates} update</>
          )}
        </span>
        <span className="flex-1" />
        {/* N-2b: the review gate — how many entries narrow capability, said before Apply. Absent
            when none do (silence is the all-clear, same rule as the row chip). */}
        {narrowing > 0 && (
          <span data-testid="narrowing-gate" className="inline-flex items-center gap-1.5 text-xs font-medium text-[#8a5300]">
            <AlertTriangle aria-hidden className="size-3.5" />
            {narrowing} {narrowing === 1 ? "entry narrows" : "entries narrow"} capability - review before applying
          </span>
        )}
        <span data-testid="nothing-changed-line" className="text-xs text-ink-faint">
          Nothing has been changed yet
        </span>
        <GlassButton onClick={onRecheck} disabled={busy}>Re-check file</GlassButton>
        <button data-testid="apply-button" onClick={onApply} disabled={applyDisabled || busy}
          className={cn("rounded-[11px] px-5 py-2 text-sm font-semibold text-white",
            applyDisabled && "cursor-not-allowed opacity-85")}
          style={{
            background: applyDisabled
              ? "linear-gradient(135deg, #8ea8f7, #b9a4f2)"
              : "linear-gradient(135deg, var(--color-primary), var(--color-aurora-violet))",
          }}>
          {busy ? "Applying..." : `Apply ${changes} change${changes === 1 ? "" : "s"}`}
        </button>
      </div>
    </>
  );
}

function PlanBar({ plan }: { plan: ImportPlan }) {
  const total = Math.max(1, plan.creates + plan.updates + plan.unchanged + plan.errors);
  const seg = (n: number) => `${(n / total) * 100}%`;
  return (
    <div className="mt-2.5 flex h-3.5 overflow-hidden rounded-lg shadow-[inset_0_0_0_1px_rgb(0_0_0/.04)]">
      {plan.creates > 0 && <i style={{ width: seg(plan.creates), background: "linear-gradient(180deg,#2bd3a4,var(--color-ok))" }} />}
      {plan.updates > 0 && <i style={{ width: seg(plan.updates), background: "linear-gradient(180deg,#5b84f5,var(--color-primary))" }} />}
      {plan.unchanged > 0 && <i style={{ width: seg(plan.unchanged), background: "#dfe2ea" }} />}
      {plan.errors > 0 && <i style={{ width: seg(plan.errors), background: "linear-gradient(180deg,#f0666b,var(--color-danger))" }} />}
    </div>
  );
}

function LegendCount({ color, n, label }: { color: string; n: number; label: string }) {
  return (
    <span className="flex items-center gap-1.5">
      <span className="inline-block size-[9px] rounded-[3px]" style={{ background: color }} />
      <b className="font-data text-sm text-ink">{n}</b> {label}
    </span>
  );
}

const RAIL: Record<string, string> = {
  CREATE: "var(--color-ok)", UPDATE: "var(--color-primary)",
  UNCHANGED: "transparent", ERROR: "var(--color-danger)",
};

function PlanRow({ entry }: { entry: PlanEntry }) {
  const diffFields = entry.diff ? Object.entries(entry.diff) : [];
  return (
    <div data-testid={`plan-row-${entry.action.toLowerCase()}`}
      className="relative grid grid-cols-[84px_1fr_auto] items-center gap-x-3.5 border-b border-hairline px-5 py-[15px] pl-6 last:border-b-0">
      <span aria-hidden className="absolute inset-y-0 left-0 w-[3px]"
        style={{ background: RAIL[entry.action] }} />
      <span className="font-data text-[10.5px] tracking-[0.04em] text-ink-faint">{entry.kind}</span>
      <span className="text-[13.5px] font-medium text-ink">
        {entry.key.replace("/", " / ")}
        {entry.action === "CREATE" && <small className="ml-2 font-data text-[11px] font-normal text-ink-faint">new</small>}
      </span>
      <Chip action={entry.action} fieldCount={diffFields.length} />

      {/* N-2b: PlanEntry.warnings — a narrowing successor edge is visible BEFORE apply. Full list
          inline (no cap, no expand): the plan review is exactly the moment to read all of it. */}
      {(entry.warnings ?? []).length > 0 && (
        <div className="col-span-full ml-[84px] mt-1.5" data-testid="plan-narrowing">
          <NarrowingChip warnings={entry.warnings ?? []} capped={false} />
        </div>
      )}

      {entry.action === "UPDATE" && diffFields.length > 0 && (
        <div className="col-span-full mb-0.5 ml-[84px] mt-1.5 max-w-[520px] overflow-hidden rounded-[10px] border border-hairline font-data text-xs">
          {diffFields.map(([field, change]) => (
            <div key={field}>
              <div className="border-b border-hairline bg-surface px-3 py-1.5 text-[10.5px] tracking-[0.05em] text-ink-faint">{field}</div>
              <div className="flex gap-2.5 bg-[#fff5f5] px-3 py-[5px] text-[#a3383d]">
                <span className="w-2.5 flex-none text-[#d4696d]">-</span>{field}: {fmt(change.from)}
              </div>
              <div className="flex gap-2.5 bg-[#f0fbf7] px-3 py-[5px] text-[#0b7a5c]">
                <span className="w-2.5 flex-none text-[#2bb890]">+</span>{field}: {fmt(change.to)}
              </div>
            </div>
          ))}
        </div>
      )}

      {entry.action === "ERROR" && (
        <div data-testid="error-callout"
          className="col-span-full mb-0.5 ml-[84px] mt-1.5 max-w-[560px] overflow-hidden rounded-[10px] border border-[#f6d5d6] text-[12.5px]">
          <div className="bg-danger/10 px-3.5 py-2 font-medium text-[#c4373d]">{entry.message}</div>
          {entry.suggestion && (
            <div className="border-t border-[#f6e7cf] bg-[#fffdf7] px-3.5 py-2 text-ink-soft">
              <span className="font-semibold text-[#b57717]">-&gt; fix: </span>{entry.suggestion}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function Chip({ action, fieldCount }: { action: PlanEntry["action"]; fieldCount: number }) {
  const shape = "inline-flex items-center gap-1 justify-self-end rounded-full px-3 py-1 text-[11.5px] font-semibold";
  switch (action) {
    case "CREATE":
      return <span className={cn(shape, "bg-ok/10 text-[#0c8a67] shadow-[0_2px_10px_-4px_rgb(23_179_137/.5)]")}><Plus aria-hidden className="inline size-3" /> create</span>;
    case "UPDATE":
      return <span className={cn(shape, "bg-primary-wash text-primary-deep shadow-[0_2px_10px_-4px_rgb(53_101_240/.5)]")}>
        <Pencil aria-hidden className="inline size-3" /> update{fieldCount > 0 && ` | ${fieldCount} field${fieldCount === 1 ? "" : "s"}`}</span>;
    case "UNCHANGED":
      return <span className={cn(shape, "bg-surface font-medium text-ink-faint")}>= unchanged</span>;
    case "ERROR":
      return <span className={cn(shape, "bg-danger/10 text-[#c4373d] shadow-[0_2px_10px_-4px_rgb(229_72_77/.5)]")}><X aria-hidden className="inline size-3" /> error</span>;
  }
}

/* ── step 3: the payoff (AuroraWash verbatim — its documented job) ─────────── */

function StepDone({ res }: { res: ImportResponse }) {
  return (
    <AuroraWash className="animate-rise-in rounded-[14px] border border-hairline shadow-(--shadow-card)">
      <div className="flex flex-col items-center px-8 py-14 text-center">
        <span className="inline-flex size-12 items-center justify-center rounded-full text-xl font-bold text-white"
          style={{ background: "linear-gradient(135deg, var(--color-aurora-mint), #3fd4ab)",
            boxShadow: "0 8px 24px -8px rgb(23 179 137 / .6)" }}><Check aria-hidden className="size-4" /></span>
        <h2 className="mt-4 text-xl font-semibold tracking-tight text-ink">Registry updated</h2>
        <p data-testid="apply-summary" className="mt-2 font-data text-sm text-ink-soft">
          {res.plan.creates} created | {res.plan.updates} updated | registry v{res.registry_version}
        </p>
        <div className="mt-6 flex gap-3">
          <Link to="/connect/providers" className="text-sm font-medium text-primary-deep hover:underline">Providers</Link>
          <span className="text-hairline">|</span>
          <Link to="/connect/models" className="text-sm font-medium text-primary-deep hover:underline">Models</Link>
        </div>
      </div>
    </AuroraWash>
  );
}

/* ── shared bits ──────────────────────────────────────────────────────────── */

function GlassButton({ children, onClick, disabled, asChild }: {
  children: React.ReactNode; onClick?: () => void; disabled?: boolean; asChild?: boolean;
}) {
  const className = "rounded-[10px] border border-hairline bg-white/75 px-4 py-2 text-[13px] font-medium text-ink backdrop-blur-md hover:bg-white disabled:opacity-60";
  if (asChild) return <span className={cn(className, "inline-block cursor-pointer")}>{children}</span>;
  return <button onClick={onClick} disabled={disabled} className={className}>{children}</button>;
}

function fmt(v: unknown): string {
  if (v == null) return "-";
  if (typeof v === "object") return JSON.stringify(v);
  return String(v);
}

function download(name: string, content: string) {
  const url = URL.createObjectURL(new Blob([content], { type: "application/json" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  a.click();
  URL.revokeObjectURL(url);
}
