import { providers } from "@/lib/registry";
import { useRegistryPage } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "./CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";

export function ProviderPicker({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const c = useRegistryPage("providers", providers.page);
  return <div className="space-y-2">
    <CollectionBrowser collection={c} label="provider choices" />
    {c.query.isError ? <QueryProblem title="Could not load providers" onRetry={() => void c.query.refetch()} /> :
      <select id="mf-provider" aria-label="Provider" value={value} disabled={c.query.isPending}
        onChange={e => onChange(e.target.value)} className="studio-select w-full">
        {!value && <option value="">Pick a provider</option>}
        {value && !c.visible.some(p => p.name === value) && <option value={value}>{value} (selected)</option>}
        {c.visible.map(p => <option key={p.id} value={p.name}>{p.name}</option>)}
      </select>}
    {c.query.isPending && <p role="status" className="text-xs text-ink-soft">Loading provider choices...</p>}
  </div>;
}
