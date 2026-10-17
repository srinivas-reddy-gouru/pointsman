import type { ConfigEntry as Entry, Mutability, Source } from "@/lib/control";
import { cn } from "@/lib/utils";
import { gatewayCeilingGuidance, readableValue } from "@/lib/settingPresentation";
import { settingTitle } from "@/lib/configStudio";

/**
 * P5a — the badge vocabulary, designed ONCE and reused by all four Control pages.
 *
 * The design law: no editable control that lies. Every entry here renders as a VALUE with
 * two badges — mutability (the load-bearing one) and provenance — and NO edit affordance.
 * Editing exists only where the DB is truth (the org-limits editor, the registry pages).
 *
 *  · boot        → "set in gateway config", the yaml key shown in mono — a restart changes it
 *  · refreshable → rebinds on the operator's refresh
 *  · live        → tuned at runtime (the cache threshold names the actuator flow in its copy)
 */

const MUTABILITY: Record<Mutability, { label: string; className: string }> = {
  boot: { label: "Restart required", className: "bg-surface text-ink-soft" },
  refreshable: { label: "Operator refresh", className: "bg-primary-wash text-primary-deep" },
  live: { label: "Runtime setting", className: "bg-ok/10 text-ok" },
};

const SOURCE: Record<Source, string> = {
  yaml: "deployment configuration",
  default: "built-in default",
  "env-override": "environment override",
  "runtime-holder": "Loaded platform rules",
};

export function MutabilityBadge({ mutability }: { mutability: Mutability }) {
  const m = MUTABILITY[mutability];
  return (
    <span data-testid="mutability-badge" data-mutability={mutability}
      className={cn("inline-flex items-center rounded-full px-2 py-0.5 text-[10.5px] font-semibold", m.className)}>
      {m.label}
    </span>
  );
}

/** One config row: key (mono) · value · badges · the teaching line. Read-only BY CONSTRUCTION —
 *  this component renders no inputs, no switches, no buttons (M-LYING-TOGGLE's target). */
export function ConfigRow({ entry }: { entry: Entry }) {
  return (
    <div data-testid="config-row" className="config-value-row border-b border-hairline px-4 py-4 last:border-b-0">
      <p className="mb-1.5 text-sm font-medium capitalize text-ink">{settingTitle(entry.key)}</p>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <span className="ml-auto flex items-center gap-1.5">
          <MutabilityBadge mutability={entry.mutability} />
          <span className="text-[10.5px] text-ink-faint">{SOURCE[entry.source]}</span>
        </span>
      </div>
      <div className="mt-1.5 font-data text-sm text-ink">
        {readableValue(entry)}
      </div>
      <p className="mt-1 text-[12.5px] text-ink-soft">{entry.description}</p>
      {gatewayCeilingGuidance(entry.key) && <p className="mt-2 text-xs leading-5 text-ink-soft">{gatewayCeilingGuidance(entry.key)}</p>}
      <SettingTechnicalDetails entry={entry} />
    </div>
  );
}

/** Exact identifiers and wire values remain available, but do not lead the reading experience. */
export function SettingTechnicalDetails({ entry, includeDescription = false }: { entry: Entry; includeDescription?: boolean }) {
  return <details className="mt-3 text-xs text-ink-soft">
    <summary className="cursor-pointer rounded py-1 font-medium">Technical details</summary>
    <dl className="mt-2 space-y-3 rounded-lg border border-hairline bg-surface p-3">
      <div><dt className="text-ink-faint">Configuration key</dt><dd className="mt-1 break-all font-data">{entry.key}</dd></div>
      <div><dt className="text-ink-faint">Exact reported value</dt><dd className="mt-1 max-h-48 overflow-auto break-words font-data"><pre className="whitespace-pre-wrap">{JSON.stringify(entry.value, null, 2)}</pre></dd></div>
      {includeDescription && <div><dt className="text-ink-faint">Gateway description</dt><dd className="mt-1 leading-5">{entry.description}</dd></div>}
    </dl>
  </details>;
}

/** Values render honestly: null = "uncapped / not set", objects as compact definition lists. */
export function ValueView({ value }: { value: unknown }) {
  if (value == null) return <span className="text-ink-faint">uncapped / not set</span>;
  if (typeof value === "boolean") return <span>{value ? "on" : "off"}</span>;
  if (Array.isArray(value)) {
    if (value.length === 0) return <span className="text-ink-faint">empty</span>;
    return <span>{value.map((v) => (typeof v === "object" ? JSON.stringify(v) : String(v))).join(", ")}</span>;
  }
  if (typeof value === "object") {
    const entries = Object.entries(value as Record<string, unknown>);
    if (entries.length === 0) return <span className="text-ink-faint">empty</span>;
    return (
      <span className="flex flex-wrap gap-x-4 gap-y-0.5">
        {entries.map(([k, v]) => (
          <span key={k} className="text-xs">
            <span className="text-ink-faint">{k}: </span>
            {v == null ? "-" : typeof v === "object" ? JSON.stringify(v) : String(v)}
          </span>
        ))}
      </span>
    );
  }
  return <span>{String(value)}</span>;
}

export function ConfigCard({ title, entries, children }: {
  title: string; entries?: Entry[]; children?: React.ReactNode;
}) {
  return (
    <section className="config-panel rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
      <h2 className="border-b border-hairline px-4 py-2.5 text-[11px] font-semibold uppercase tracking-[0.08em] text-ink-faint">
        {title}
      </h2>
      {entries?.map((e) => <ConfigRow key={e.key} entry={e} />)}
      {children}
    </section>
  );
}
