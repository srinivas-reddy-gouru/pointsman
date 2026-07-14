import { Pencil } from "lucide-react";
import { cn } from "@/lib/utils";
import type { EffectiveLimits } from "@/lib/hierarchy";

/** active / suspended status chip (working-page semantics, used sparingly). */
export function StatusChip({ status }: { status: string }) {
  const active = status === "ACTIVE";
  return (
    <span className={cn("inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[11px] font-medium",
      active ? "bg-ok/10 text-[#0c7a5c]" : "bg-warn/12 text-[#9a6516]")}>
      <span aria-hidden className={cn("size-1.5 rounded-full", active ? "bg-ok" : "bg-warn")} />
      {active ? "active" : "suspended"}
    </span>
  );
}

/** name (medium ink) over a mono short id — the identity cell. */
export function NameCell({ name, id }: { name: string; id: string }) {
  return (
    <div>
      <div className="font-medium text-ink">{name}</div>
      <div className="mt-0.5 font-data text-[11px] text-ink-faint">{id.slice(0, 8)}…</div>
    </div>
  );
}

/** A batched child count (never a per-row query); "—" when absent. */
export function CountCell({ n }: { n: number | null }) {
  return <span className="font-data text-ink-soft">{n == null ? "—" : n.toLocaleString()}</span>;
}

/**
 * Slice 2b — the per-row "Edit limits" affordance. Hover-revealed (like the drill chevron) so a 25-row
 * table stays scannable, but keyboard-focusable (Tab reveals it via focus-visible) for a11y. Its onClick
 * stops propagation so opening the editor never triggers the row's drill (M-EDIT-NOT-DRILL).
 */
export function EditLimitsButton({ onEdit }: { onEdit: () => void }) {
  return (
    <button
      data-testid="edit-limits"
      onClick={(e) => { e.stopPropagation(); onEdit(); }}
      className="inline-flex items-center gap-1.5 rounded-lg border border-hairline bg-ground px-2.5 py-1 text-[11.5px]
                 font-medium text-ink-soft opacity-0 transition-opacity duration-(--duration-fast)
                 hover:border-hairline hover:bg-surface hover:text-ink
                 group-hover:opacity-100 focus-visible:opacity-100">
      <Pencil aria-hidden className="size-3" /> Edit limits
    </button>
  );
}

/** A neutral provenance chip for the binding ancestor ("↓ org" / "org") — NOT an attention tone. A parent
 *  binding a child is the normal, expected state; --warn is reserved for genuine attention (Slice 3's spend). */
function SourceChip({ source, down }: { source: string | null; down?: boolean }) {
  if (!source) return null;
  return (
    <span className="rounded-full border border-hairline bg-surface px-1.5 py-px text-[10px] font-medium text-ink-faint">
      {down ? "↓ " : ""}{source}
    </span>
  );
}

/**
 * Slice 2b — the limit picture in the reserved column: the BUDGET set vs. effective (min-wins), read
 * straight from the server's per-row {@code effective_limits} (never a client-side min), with a muted
 * secondary line for the other set metrics. Four states — set ($200) / parent-binds ($500 → $300, the
 * superseded set dimmed, the source neutral) / inherit (inherit → $300 · org) / uncapped (—). No spend
 * bar — utilization waits for Slice 3's rollup.
 */
export function LimitCell({ eff, showSecondary = true }: { eff: EffectiveLimits | null; showSecondary?: boolean }) {
  if (!eff) return <span aria-hidden />;   // absent (never "0") — the org-users list doesn't resolve it
  const b = eff.budget_usd;
  // the muted secondary line (other set metrics) — suppressed where rpm/tpm already have their own columns (keys leaf)
  const others = !showSecondary ? [] : (["rpm", "tpm", "concurrency"] as const)
    .filter((k) => eff[k].set != null)
    .map((k) => `${k === "concurrency" ? "conc" : k} ${eff[k].set!.toLocaleString()}`);

  let primary: React.ReactNode;
  if (b.set == null && b.effective == null) {
    primary = <span className="text-ink-faint">—</span>;
  } else if (b.set == null) {
    primary = <><span className="text-ink-soft">inherit</span><span className="text-ink-faint">→</span>
      <span className="font-semibold text-ink">${b.effective}</span><SourceChip source={b.ceiling_source} /></>;
  } else if (b.effective != null && b.effective < b.set) {
    primary = <><span className="text-ink-faint">${b.set}</span><span className="text-ink-faint">→</span>
      <span className="font-semibold text-ink">${b.effective}</span><SourceChip source={b.ceiling_source} down /></>;
  } else {
    primary = <span className="text-ink">${b.set}</span>;
  }

  return (
    <div className="flex flex-col gap-0.5 leading-tight">
      <div className="flex items-center gap-1.5 font-data text-[12.5px]" data-testid="limit-primary">{primary}</div>
      {others.length > 0 && <div className="font-sans text-[10.5px] text-ink-faint">{others.join(" · ")}</div>}
    </div>
  );
}

/**
 * A BOUNDED summary of a key's allowed models — never the list itself. A key may allow thousands of
 * models; rendering them inline would blow up the row and its height. The row shows "all models" or
 * a count ("1,024 models"); the full list lives in the key detail panel (click the row). This is the
 * scale rule applied to a cell: unbounded collections summarize in the list, expand on drill.
 */
export function ModelsSummary({ models }: { models: string[] | null }) {
  if (!models || models.length === 0) {
    return (
      <span className="inline-flex rounded-full bg-primary-wash px-2 py-0.5 text-[11px] font-medium text-primary-deep">
        all models
      </span>
    );
  }
  return (
    <span data-testid="models-summary"
      className="inline-flex items-center rounded-full border border-hairline bg-surface px-2 py-0.5 text-[11px] text-ink-soft">
      <span className="font-data font-medium text-ink">{models.length.toLocaleString()}</span>
      {" "}model{models.length === 1 ? "" : "s"}
    </span>
  );
}
