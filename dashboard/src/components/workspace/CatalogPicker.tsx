import { ApiError } from "@/lib/api";
import { useEffect } from "react";
import { useCatalogPage } from "@/lib/useCatalogPage";
import { useQuery } from "@tanstack/react-query";
import { catalogEntry, isAlias, type CatalogScope } from "@/lib/catalog";
import { CollectionBrowser } from "./CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";

/** Discovery always uses the supplied caller key; a missing key means serviceable catalog, never an access grant. */
export function CatalogPicker({ rawKey, value, onChange, label, id, disabled, enabled = true, autoSelectFirst = false, kind = "all", context, empty = "Choose a model or group" }: {
  rawKey?: string; value: string; onChange: (value: string) => void; label: string; id?: string; disabled?: boolean; enabled?: boolean; autoSelectFirst?: boolean; kind?: "all" | "model"; context?: CatalogScope; empty?: string;
}) {
  const c = useCatalogPage(rawKey, enabled, kind, context);
  const first = c.visible.find(e => !isAlias(e))?.id;
  useEffect(() => { if (autoSelectFirst && !value && first) onChange(first); }, [autoSelectFirst, value, first, onChange]);
  // The collection key already carries the credential revision without exposing the secret.
  const exact = useQuery({ queryKey: [...c.scopeKey, "selected", value],
    queryFn: () => catalogEntry(value, rawKey, context), enabled: enabled && !!value && !c.visible.some(e => e.id === value), retry: false });
  return <div className="space-y-2">
    {enabled && <CollectionBrowser collection={c} label={label} />}
    {enabled && c.query.isError && <QueryProblem title="Could not load available models" onRetry={() => void c.query.refetch()} />}
    <select id={id} aria-label={label} value={value} disabled={disabled || !enabled || c.pending}
      className="studio-select w-full" onChange={e => onChange(e.target.value)}>
      <option value="">{empty}</option>
      {value && !c.visible.some(e => e.id === value) && <option value={value}>{value} ({exact.isSuccess ? "selected" : exact.isError ? (exact.error instanceof ApiError&&exact.error.status===404?"unavailable to this caller":"availability unknown; retry the read") : "checking availability"})</option>}
      {c.visible.filter(e => !isAlias(e)).map(e => <option key={e.id} value={e.id}>{e.id}{e.object === "model-group" ? " (group)" : ""}</option>)}
    </select>
    {exact.isError&&!(exact.error instanceof ApiError&&exact.error.status===404)&&<QueryProblem title="Could not verify the selected model" onRetry={()=>void exact.refetch()}/>}
    {enabled && !rawKey && <p className="text-xs text-ink-faint">{context ? "Configuration scope: authorized choices for this placement. A different key may have narrower access." : "Serviceable catalog. Each key's effective permissions still apply."}</p>}
  </div>;
}
