import { useState, type ReactNode } from "react";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "./CollectionBrowser";
import { Button } from "@/components/ui/button";

/** Rendering controls for an already complete local operation. Validation and export always use the original input. */
export function LocalReview<T>({ rows, label, describe, children }: {
  rows: T[]; label: string; describe: (row: T) => { id: string; text: string; entity?: string; operation?: string; blocking?: boolean };
  children: (row: T) => ReactNode;
}) {
  const [entity, setEntity] = useState("");
  const [operation, setOperation] = useState("");
  const [errorsOnly, setErrorsOnly] = useState(false);
  const all = rows.map((row,index) => { const d = describe(row); return { row, ...d, id: `${d.id}:${index}` }; });
  const errors = all.filter(r => r.blocking).length;
  const filtered = all.filter(r => (!entity || r.entity === entity) && (!operation || r.operation === operation) && (!errorsOnly || r.blocking));
  const c = useCollection(filtered, r => r.text);
  return <div className="space-y-3">
    <p className="text-xs text-ink-soft">Complete local review: {rows.length} entries; {errors} blocking errors. Paging changes this view; validation and export cover the complete operation.</p>
    <div className="flex flex-wrap items-end gap-2">
      {all.some(r => r.entity) && <label className="text-xs">Entity<select aria-label={`${label} entity`} className="studio-select ml-2" value={entity} onChange={e => { setEntity(e.target.value); c.setPage(0); }}><option value="">All</option>{[...new Set(all.map(r => r.entity).filter(Boolean))].map(v => <option key={v}>{v}</option>)}</select></label>}
      {all.some(r => r.operation) && <label className="text-xs">Operation<select aria-label={`${label} operation`} className="studio-select ml-2" value={operation} onChange={e => { setOperation(e.target.value); c.setPage(0); }}><option value="">All</option>{[...new Set(all.map(r => r.operation).filter(Boolean))].map(v => <option key={v}>{v}</option>)}</select></label>}
      {errors > 0 && <Button size="sm" variant="outline" onClick={() => { setEntity(""); setOperation(""); setErrorsOnly(!errorsOnly); c.setSearch(""); c.setPage(0); }}>{errorsOnly ? "Show all entries" : `Go to blocking errors (${errors})`}</Button>}
    </div>
    <CollectionBrowser collection={c} label={label} />
    <div role="list">{c.visible.map(r => <div role="listitem" key={r.id}>{children(r.row)}</div>)}</div>
  </div>;
}
