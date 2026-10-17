import { useEffect } from "react";
import { useCatalogPage } from "@/lib/useCatalogPage";
import { useQuery } from "@tanstack/react-query";
import { catalogEntry, isAlias } from "@/lib/catalog";
import { CollectionBrowser } from "./CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";

/** Discovery always uses the supplied caller key; a missing key means serviceable catalog, never an access grant. */
export function CatalogPicker({ rawKey, value, onChange, label, id, disabled, enabled = true, autoSelectFirst = false }: {
  rawKey?: string; value: string; onChange: (value: string) => void; label: string; id?: string; disabled?: boolean; enabled?: boolean; autoSelectFirst?: boolean;
}) {
  const c = useCatalogPage(rawKey, enabled);
  const first = c.visible.find(e => !isAlias(e))?.id;
  useEffect(() => { if (autoSelectFirst && !value && first) onChange(first); }, [autoSelectFirst, value, first, onChange]);
  // The collection key already carries the credential revision without exposing the secret.
  const exact = useQuery({ queryKey: [...c.scopeKey, "selected", value],
    queryFn: () => catalogEntry(value, rawKey), enabled: enabled && !!value && !c.visible.some(e => e.id === value), retry: false });
  return <div className="space-y-2">
    <CollectionBrowser collection={c} label={label} />
    {c.query.isError && <QueryProblem title="Could not load available models" onRetry={() => void c.query.refetch()} />}
    <select id={id} aria-label={label} value={value} disabled={disabled || !enabled || c.pending}
      className="studio-select w-full" onChange={e => onChange(e.target.value)}>
      <option value="">Choose a model or group</option>
      {value && !c.visible.some(e => e.id === value) && <option value={value}>{value} ({exact.isSuccess ? "selected" : exact.isError ? "unavailable to this caller" : "checking availability"})</option>}
      {c.visible.filter(e => !isAlias(e)).map(e => <option key={e.id} value={e.id}>{e.id}{e.object === "model-group" ? " (group)" : ""}</option>)}
    </select>
    {!rawKey && <p className="text-xs text-ink-faint">Serviceable catalog. Each key’s effective permissions still apply.</p>}
  </div>;
}
