import { useMemo, useState } from "react";
import { Search } from "lucide-react";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Badge } from "@/components/ui/badge";
import { LimitCell } from "@/components/hierarchy/cells";
import type { Key } from "@/lib/keys";

/**
 * The key detail panel — where the row's compact summary expands to the full truth. Built to
 * survive a key that allows THOUSANDS of models: the allow-list renders in a bounded, scrollable,
 * searchable area (a filter appears past a threshold), never an unbounded wall. The row stays
 * glanceable; the complete detail lives here, one click deep. Lifecycle actions (Test / Rotate /
 * Revoke) move here too, so the list row is uncluttered.
 */
export function KeyDetail({ keyRow, onClose, onTest, onRotate, onRevoke, onEditLimits, onClassify, rotating, jobRan = false, resolution }: {
  keyRow: Key | null;
  onClose: () => void;
  onTest: (k: Key) => void;
  onRotate: (k: Key) => void;
  onRevoke: (k: Key) => void;
  /** V34: offered for UNCLASSIFIED keys only - a declared kind has no affordance at all. */
  onClassify?: (k: Key) => void;
  onEditLimits?: (k: Key) => void;   // Slice 2b — opens the shared limit editor at the key level
  rotating: boolean;
  jobRan?: boolean;                  // Slice 3c — did the rollup run this window (page-level)
  /** 16 Oct 2026: the key's model resolution section, rendered by the page that owns the queries */
  resolution?: React.ReactNode;
}) {
  const [filter, setFilter] = useState("");
  const models = keyRow?.allowed_models ?? null;
  const allModels = !models || models.length === 0;

  const shown = useMemo(() => {
    if (allModels) return [];
    const q = filter.trim().toLowerCase();
    return q ? models!.filter((m) => m.toLowerCase().includes(q)) : models!;
  }, [models, filter, allModels]);

  return (
    <Dialog open={!!keyRow} onOpenChange={(o) => { if (!o) { setFilter(""); onClose(); } }}>
      <DialogContent className="max-w-2xl">
        {keyRow && (
          <>
            <DialogHeader>
              <DialogTitle className="flex items-center gap-2">
                <span className="font-data text-[15px]">{keyRow.key_prefix}...</span>
                <StatusPill status={keyRow.status} />
              </DialogTitle>
            </DialogHeader>
            {keyRow.label && <p className="-mt-1 text-sm text-ink-soft">{keyRow.label}</p>}

            {/* Slice 3c — the spend picture: the same recomposed cell the list row shows (free — the row
                is already hydrated with the rollup). Leads the drawer; the scalar Budget fact drops (the
                cell carries it, once). */}
            <div className="mt-4 rounded-(--radius-control) border border-hairline bg-surface px-3.5 py-3">
              <div className="mb-1.5 text-[10.5px] font-medium uppercase tracking-[0.07em] text-ink-faint">Budget usage</div>
              <LimitCell eff={keyRow.effective_limits ?? null} rollup={keyRow.rollup} jobRan={jobRan} />
            </div>

            {/* scalar facts — a compact definition grid */}
            <dl className="mt-4 grid grid-cols-2 gap-x-6 gap-y-3 sm:grid-cols-3">
              <Fact label="RPM" value={keyRow.rate_limit_rpm ?? "-"} />
              <Fact label="TPM" value={keyRow.rate_limit_tpm != null ? keyRow.rate_limit_tpm.toLocaleString() : "-"} />
              <Fact label="Expires" value={keyRow.expires_at ? new Date(keyRow.expires_at).toLocaleDateString() : "never"} />
              <Fact label="Created" value={keyRow.created_at ? new Date(keyRow.created_at).toLocaleDateString() : "-"} />
              <Fact label="Key id" value={<span className="font-data text-xs">{keyRow.id.slice(0, 8)}...</span>} />
            </dl>

            {resolution && <div className="mt-5 border-t border-hairline pt-4">{resolution}</div>}

            {/* the allow-list — bounded, scrollable, searchable at scale */}
            <div className="mt-5 border-t border-hairline pt-4">
              <div className="mb-2 flex items-center justify-between gap-3">
                <div className="text-[11px] font-semibold uppercase tracking-[0.08em] text-ink-faint">
                  Allowed models
                </div>
                {allModels
                  ? <Badge variant="primary">no key-level limit</Badge>
                  : <span className="font-data text-xs text-ink-soft" data-testid="models-count">
                      {models!.length.toLocaleString()} model{models!.length === 1 ? "" : "s"}</span>}
              </div>

              {allModels ? (
                <p className="text-[13px] leading-relaxed text-ink-soft">
                  This key can call <b className="text-ink">any enabled model</b> - no allow-list restricts it.
                </p>
              ) : (
                <div>
                  {models!.length > 12 && (
                    <div className="relative mb-2">
                      <Search aria-hidden className="pointer-events-none absolute left-3 top-1/2 size-[14px] -translate-y-1/2 text-ink-faint" />
                      <Input value={filter} onChange={(e) => setFilter(e.target.value)}
                        placeholder={`Filter ${models!.length.toLocaleString()} models...`}
                        aria-label="Filter models" className="h-8 pl-9 text-xs" />
                    </div>
                  )}
                  <div data-testid="models-list"
                    className="max-h-56 overflow-y-auto rounded-(--radius-control) border border-hairline bg-surface p-2.5">
                    <div className="flex flex-wrap gap-1.5">
                      {shown.map((m) => (
                        <span key={m} className="rounded-full border border-hairline bg-ground px-2 py-0.5 font-data text-[11px] text-ink-soft">{m}</span>
                      ))}
                      {shown.length === 0 && <span className="px-1 text-xs text-ink-faint">No models match "{filter.trim()}".</span>}
                    </div>
                  </div>
                </div>
              )}
            </div>

            {/* lifecycle actions */}
            <div className="mt-5 flex items-center justify-end gap-2 border-t border-hairline pt-4">
              {onEditLimits && (
                <Button variant="outline" size="sm" className="mr-auto" data-testid="edit-limits"
                  onClick={() => onEditLimits(keyRow)}>Edit limits</Button>
              )}
              {keyRow.kind === "UNCLASSIFIED" && onClassify && (
                <Button variant="outline" size="sm" data-testid="classify-action"
                  onClick={() => onClassify(keyRow)}>Classify</Button>
              )}
              <Button variant="outline" size="sm" onClick={() => onTest(keyRow)}>Test</Button>
              <Button variant="outline" size="sm" disabled={rotating} onClick={() => onRotate(keyRow)}>Rotate</Button>
              <Button variant="ghost" size="sm" className="text-danger hover:text-danger" onClick={() => onRevoke(keyRow)}>Revoke</Button>
            </div>
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

function Fact({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div>
      <dt className="text-[10.5px] font-medium uppercase tracking-[0.07em] text-ink-faint">{label}</dt>
      <dd className="mt-0.5 font-data text-[13px] text-ink">{value}</dd>
    </div>
  );
}

function StatusPill({ status }: { status: string }) {
  const active = status === "ACTIVE";
  return (
    <span className={`inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[10px] font-medium ${active ? "bg-ok/10 text-[#0c7a5c]" : "bg-[#f2f3f6] text-ink-faint"}`}>
      <span aria-hidden className={`size-1.5 rounded-full ${active ? "bg-ok" : "bg-ink-faint"}`} />
      {status.toLowerCase()}
    </span>
  );
}
