import { cn } from "@/lib/utils";

/**
 * Slice 3b — the utilization bar: spend against effective budget, in one component reused by the flat ops
 * view (Budget usage) and 3c's drill {@code LimitCell}. Spend + effective are the SERVER's resolved rollup
 * values; the client never recomputes the min. Five honest states:
 *
 * <ul>
 *   <li><b>over</b> (≥100%) — {@code --danger} fill; carries the two-cause help (recorded-before-tightened
 *       / actual-exceeded-estimate) since &gt;100% under a rate limiter looks impossible but isn't;</li>
 *   <li><b>near</b> (≥80%) — {@code --warn} fill (attention);</li>
 *   <li><b>under</b> — neutral fill, no alarm colour (the common case carries no colour);</li>
 *   <li><b>uncapped</b> ({@code effective == null}) — NO bar at all; a bar implies a ceiling that doesn't
 *       exist (M-BAR-NO-FAKE-ZERO);</li>
 *   <li><b>no rollup row</b> — {@code $0 · no spend} when the job ran, an em dash "—" when it never has
 *       (never a fabricated 0%; 3c's drill states).</li>
 * </ul>
 */
export function UtilizationBar({
  spend,
  effective,
  utilization,
  hasRollup = true,
  jobRan = true,
}: {
  spend: number;
  effective: number | null;
  /** The server's spend/effective ratio; falls back to spend/effective only if absent. */
  utilization?: number | null;
  /** false ⇒ no rollup row for this entity (3c). */
  hasRollup?: boolean;
  /** with hasRollup=false: did the rollup job run this window? true ⇒ genuine $0; false ⇒ unknown "—". */
  jobRan?: boolean;
}) {
  if (!hasRollup) {
    return jobRan ? (
      <span className="font-data text-[12px] text-ink-faint" data-testid="util-zero">${0} | no spend</span>
    ) : (
      <span className="text-ink-faint" data-testid="util-unknown">-</span>
    );
  }

  if (effective == null) {
    // uncapped — NO bar (not empty, not full, not 0%): a bar would imply a ceiling that isn't set.
    return (
      <span className="font-data text-[12px] text-ink-soft" data-testid="util-uncapped">
        {money(spend)}
        <span className="ml-1.5 rounded-full border border-hairline px-1.5 py-px font-sans text-[10px] text-ink-faint">
          no budget
        </span>
      </span>
    );
  }

  const ratio = utilization ?? (effective > 0 ? spend / effective : 0);
  const pct = Math.round(ratio * 100);
  const state = ratio >= 1 ? "over" : ratio >= 0.8 ? "near" : "under";
  const help =
    state === "over"
      ? "Over 100% is possible: spend was recorded before the limit was tightened below it (we stop new "
        + "spend, we can't un-spend), or a request's final cost exceeded the pre-call estimate it was admitted on."
      : undefined;

  return (
    <div className="flex min-w-[210px] items-center gap-2.5" data-testid={`util-${state}`} title={help}>
      <div className={cn("relative h-[7px] w-[118px] flex-none overflow-hidden rounded-full bg-[#eef0f4]",
        state === "over" && "ring-1 ring-inset ring-danger/35")}>
        <div
          className={cn("absolute left-0 top-0 h-full rounded-full",
            state === "under" && "bg-[#c2c7d2]", state === "near" && "bg-warn", state === "over" && "bg-danger")}
          style={{ width: Math.min(pct, 100) + "%" }}
        />
      </div>
      <div className="whitespace-nowrap font-data text-[12px]">
        <span className="text-ink">{money(spend)}</span>{" "}
        <span className="text-ink-faint">/ {money(effective)}</span>{" | "}
        <span className={cn("font-semibold",
          state === "under" && "text-ink-soft", state === "near" && "text-[#9a6516]", state === "over" && "text-danger")}>
          {pct}%
        </span>
      </div>
    </div>
  );
}

/** Compact dollars — whole when integral, else two decimals; never a raw float tail. */
function money(usd: number): string {
  const rounded = Math.round(usd * 100) / 100;
  return "$" + (Number.isInteger(rounded) ? rounded.toLocaleString() : rounded.toFixed(2));
}
