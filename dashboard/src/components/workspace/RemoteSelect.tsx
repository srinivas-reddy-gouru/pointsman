import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "./CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";
import type { SelectOption } from "./SearchableSelect";

export function RemoteSelect({ scope, load, value, onChange, label, id, testId, empty = "Choose an option", disabled, enabled = true }: {
  scope: readonly unknown[]; load: (page: number, size: number, search: string) => Promise<{ items: SelectOption[]; total: number }>;
  value: string; onChange: (value: string) => void; label: string; id?: string; testId?: string; empty?: string; disabled?: boolean; enabled?: boolean;
}) {
  const c = useServerCollection(scope, load, enabled);
  return <div className="space-y-2 min-w-0">
    <CollectionBrowser collection={c} label={label} />
    {c.query.isError && <QueryProblem title={`Could not load ${label.toLowerCase()}`} onRetry={() => void c.query.refetch()} />}
    <select className="studio-select w-full" id={id} data-testid={testId} aria-label={label} value={value} disabled={disabled || !enabled || c.pending}
      onChange={e => onChange(e.target.value)}>
      <option value="">{empty}</option>
      {value && !c.visible.some(o => o.value === value) && <option value={value}>{value} (selected; validated when saved)</option>}
      {c.visible.map(o => <option key={o.value} value={o.value}>{o.label}</option>)}
    </select>
  </div>;
}
