import { Pencil } from "lucide-react";
import { cn } from "@/lib/utils";
import { UtilizationBar } from "@/components/hierarchy/UtilizationBar";
import type { EffectiveLimits, RollupView } from "@/lib/hierarchy";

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
      <div className="mt-0.5 font-data text-[11px] text-ink-faint">{id.slice(0, 8)}...</div>
    </div>
  );
}

/** A batched child count (never a per-row query); "—" when absent. */
export function CountCell({ n }: { n: number | null }) {
  return <span className="font-data text-ink-soft">{n == null ? "-" : n.toLocaleString()}</span>;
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
      {down ? "from " : ""}{source}
    </span>
  );
}

/**
 * Slice 3c — the recomposed limit cell: 3b's spend bar folded into 2b's limit picture. ONE structure across
 * every state — line 1 is the spend picture (the bar / $0 / — / uncapped), line 2 is the limit context via
 * {@link limitContext}, the SAME renderer for every line-1 branch so the clamp/inherit/divergence vocabulary
 * can't fork between paths (M-CELL-ONE-VOCABULARY). Effective renders exactly once (the bar's denominator, or
 * line 2's value when there's no bar — M-NO-DOUBLE-PRINT). The bar's denominator is the ROLLUP's as-of
 * effective, never the clamp's current one (M-BAR-DENOMINATOR-IS-ROLLUP); when they differ (a limit changed
 * since the last rollup) the divergence note discloses the current limit, reachable from EVERY path including
 * uncapped (M-DIVERGENCE-REACHABLE).
 *
 * @param eff the current limit (2b clamp) — drives line 2. @param rollup the as-of spend triple (null = no
 *   rollup row this window). @param jobRan whether the rollup ran this window (page-level) — distinguishes a
 *   genuine $0 from an unknown "—".
 */
export function LimitCell({ eff, rollup, jobRan = false }:
  { eff: EffectiveLimits | null; rollup?: RollupView | null; jobRan?: boolean }) {
  const hasRollup = rollup != null;
  if (!eff && !hasRollup) return <span aria-hidden />;   // neither a limit nor spend → nothing to show

  const b = eff?.budget_usd;
  const limitSet = b?.set ?? null;
  const limitEffective = b?.effective ?? null;
  const limitSource = b?.ceiling_source ?? null;
  const rollupEffective = rollup?.effective_usd ?? null;
  // the current limit differs from what the rollup measured against → a limit change since as_of
  const diverged = hasRollup && (rollupEffective ?? null) !== (limitEffective ?? null);

  let line1: React.ReactNode;
  let ceilingShownOnLine1: boolean;
  if (!hasRollup) {
    line1 = jobRan
      ? <span className="font-data text-[12px] text-ink-faint" data-testid="cell-zero">$0 | no spend</span>
      : <span className="text-ink-faint" data-testid="cell-unknown">-</span>;
    ceilingShownOnLine1 = false;                              // no bar → line 2 must carry the limit value
  } else if (rollupEffective == null) {
    // uncapped at as_of → NO bar; tense the tag when a budget has since been set (the tweak)
    line1 = (
      <span className="font-data text-[12px] text-ink-soft" data-testid="cell-uncapped">
        ${rollup!.spend_usd}
        <span className="ml-1.5 rounded-full border border-hairline px-1.5 py-px font-sans text-[10px] text-ink-faint">
          {diverged ? "was uncapped" : "no budget"}
        </span>
      </span>
    );
    ceilingShownOnLine1 = true;
  } else {
    line1 = <UtilizationBar spend={rollup!.spend_usd} effective={rollupEffective} utilization={rollup!.utilization} />;
    ceilingShownOnLine1 = true;
  }

  const line2 = limitContext(limitSet, limitEffective, limitSource, diverged, !ceilingShownOnLine1);
  return (
    <div className="flex flex-col gap-0.5 leading-tight" data-testid="limit-cell">
      <div className="flex min-h-[18px] items-center">{line1}</div>
      {line2}
    </div>
  );
}

/**
 * Line 2 — the limit context. ONE vocabulary, called by every {@link LimitCell} line-1 branch. Pure over the
 * limit config + the divergence flag; {@code showValue} prints the effective NUMBER only when no bar carries
 * it (so it's never printed twice). Returns null when there's nothing to add.
 */
function limitContext(set: number | null, effective: number | null, source: string | null,
                      diverged: boolean, showValue: boolean): React.ReactNode {
  if (diverged) {
    // NEUTRAL (a divergence needs no action; "changed since" carries the meaning, not a colour)
    const now = effective == null ? "no budget" : `$${effective}`;
    return <Line data-testid="cell-diverged"><span className="text-ink-soft">limit now {now}</span><SourceChip source="changed since" /></Line>;
  }
  if (effective == null) {
    return showValue ? <Line><span className="text-ink-soft">no budget</span></Line> : null;
  }
  if (set == null) {
    return <Line data-testid="cell-inherit">
      <span className="text-ink-soft">{showValue ? `inherit -> $${effective}` : "inherit"}</span>
      <SourceChip source={source} />
    </Line>;
  }
  if (set !== effective) {
    return <Line data-testid="cell-clamped">
      <span className="text-ink-soft">{showValue ? `set $${set} -> $${effective}` : `set $${set}`}</span>
      <SourceChip source={source} down />
    </Line>;
  }
  return showValue ? <Line><span className="text-ink-soft">limit ${effective}</span></Line> : null;
}

/** The muted line-2 shell. */
function Line({ children, ...rest }: { children: React.ReactNode } & Record<string, unknown>) {
  return <div className="flex items-center gap-1.5 font-data text-[11px] text-ink-faint" {...rest}>{children}</div>;
}

/**
 * Slice 3c — the drill's spend-freshness chip: when the spend on this page was computed, plus the window
 * disclosure. {@code as of 11:59 pm · window of Jul 14} appears only when the displayed window is behind the
 * current one (a no-traffic window carried under a fresh {@code as_of}); the common case stays just the time.
 * Renders nothing until the rollup has run (the cells show "—").
 */
export function RollupFreshness({ asOf, staleWindow }: { asOf?: string | null; staleWindow?: string | null }) {
  if (!asOf) return null;
  const time = new Date(asOf).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  const win = staleWindow
    ? ` | window of ${new Date(staleWindow).toLocaleDateString([], { month: "short", day: "numeric" })}`
    : "";
  return (
    <span data-testid="rollup-freshness"
      className="inline-flex flex-none items-center gap-1.5 whitespace-nowrap rounded-full border border-hairline bg-surface px-2.5 py-1 text-[11.5px] text-ink-faint">
      <span aria-hidden className="size-1.5 rounded-full bg-ok" />
      spend as of {time}{win}
    </span>
  );
}

/**
 * A BOUNDED summary of a key's allowed models — never the list itself. A key may allow thousands of
 * models; rendering them inline would blow up the row and its height. The row shows "no key-level limit" or
 * a count ("1,024 models"); the full list lives in the key detail panel (click the row). This is the
 * scale rule applied to a cell: unbounded collections summarize in the list, expand on drill.
 */
export function ModelsSummary({ models }: { models: string[] | null }) {
  if (!models || models.length === 0) {
    return (
      <span className="inline-flex rounded-full bg-primary-wash px-2 py-0.5 text-[11px] font-medium text-primary-deep">
        no key-level limit
      </span>
    );
  }
  return (
    <span data-testid="models-summary"
      className="inline-flex items-center rounded-full border border-hairline bg-surface px-2 py-0.5 text-[11px] text-ink-soft">
      <span className="font-data font-medium text-ink">{models.length.toLocaleString()}</span>
      {" "}model{models.length === 1 ? "" : "s"}
    </span>
  );
}
