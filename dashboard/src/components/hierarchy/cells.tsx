import { cn } from "@/lib/utils";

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

/** The Users column, deferred to the 1b tier — dimmed, honest about why it's blank. */
export function DeferredCell({ label = "with the Users tier (1b)" }: { label?: string }) {
  return <span title={`arrives ${label}`} className="font-data text-ink-faint/50">—</span>;
}

/** The reserved utilization slot — Slice 2 fills it; empty (not "0") in 1a so it never lies. */
export function ReservedCell() {
  return <span aria-hidden />;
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
