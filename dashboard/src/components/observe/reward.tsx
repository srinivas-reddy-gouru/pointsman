import { cn } from "@/lib/utils";
import type { Provenance } from "@/lib/decisions";

/**
 * P6a — the reward cell and provenance chip: the two glanceable honesty primitives of the feed row.
 * Kept in one file because they always travel together (a row is "what the router did · how it turned out").
 */

/**
 * The three reward states, never conflated (M-REWARD-PENDING-NOT-ZERO, the FE half):
 *   · null            → PENDING — outcome not landed. A neutral "—", labeled "pending". NEVER a 0.
 *   · 0 (settled)     → a genuine FAILURE (error_penalty short-circuit). Danger "0.00", labeled "failed".
 *   · value           → the settled reward + a proportional bar.
 * The caller passes `settled` = (reward_at != null) so a 0 can be told apart from a not-yet-scored row
 * even if the value happens to read 0.
 */
export function RewardCell({ reward, settled }: { reward: number | null; settled: boolean }) {
  if (reward === null || !settled) {
    return (
      <span className="inline-flex items-center justify-end gap-2">
        <span className="font-data text-[15px] text-ink-faint">-</span>
        <span className="text-[11px] text-ink-faint">pending</span>
      </span>
    );
  }
  if (reward === 0) {
    return (
      <span className="inline-flex items-center justify-end gap-2">
        <span className="font-data text-[15px] font-medium text-danger">0.00</span>
        <span className="text-[11px] text-danger">failed</span>
      </span>
    );
  }
  const pct = Math.round(Math.min(Math.max(reward, 0), 1) * 100);
  return (
    <span className="inline-flex items-center justify-end gap-2">
      <span className="h-1 w-10 overflow-hidden rounded-full bg-hairline">
        <span className="block h-full rounded-full bg-ok" style={{ width: `${pct}%` }} />
      </span>
      <span className="font-data text-[15px] font-medium text-ink">{reward.toFixed(2)}</span>
    </span>
  );
}

const PROVENANCE: Record<Provenance, { label: string; cls: string }> = {
  posterior: { label: "exploit", cls: "bg-primary-wash text-primary-deep" },
  exploration_floor: { label: "explore", cls: "bg-warn/12 text-[#9a6516]" },
  uniform_prior: { label: "cold-start", cls: "bg-surface text-ink-soft" },
  cost: { label: "cost", cls: "bg-[#e6f4ef] text-ok" },
};

/** The provenance chip — WHY the router picked this arm, in one glanceable word.
 *  A null/unknown provenance (e.g. a static-strategy row) reads a neutral "—" chip, never a guessed label. */
export function ProvenanceChip({ provenance }: { provenance: Provenance | null }) {
  const p = provenance ? PROVENANCE[provenance] : null;
  return (
    <span className={cn("inline-flex items-center rounded-md px-2 py-0.5 text-[11.5px] font-medium",
      p ? p.cls : "bg-surface text-ink-faint")}>
      {p ? p.label : "-"}
    </span>
  );
}

export { PROVENANCE };
