import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "./CollectionBrowser";

export type SelectOption = { value: string; label: string; group?: string };
/** Native keyboard selection, bounded options, and a pinned selection across searches/pages. */
export function SearchableSelect({ options, value, onChange, label, id, testId, disabled, placeholder = "Choose an option" }: {
  options: SelectOption[]; value: string; onChange: (value: string) => void; label: string;
  id?: string; testId?: string; disabled?: boolean; placeholder?: string;
}) {
  const unique = [...new Map(options.map(o => [o.value, o])).values()];
  const c = useCollection(unique, o => `${o.label} ${o.value}`, 25);
  const selected = unique.find(o => o.value === value);
  const pinned = !c.visible.some(o => o.value === value);
  return <div className="min-w-0 space-y-2">
    {(unique.length > 25 || c.search) && <CollectionBrowser collection={c} label={label} />}
    <select id={id} data-testid={testId} aria-label={label} value={value} disabled={disabled}
      onChange={e => onChange(e.target.value)} className="studio-select w-full max-w-full">
      {pinned && <option value={value}>{selected?.label ?? (value ? `${value} (unavailable)` : placeholder)}</option>}
      {[...new Set(c.visible.map(o => o.group ?? ""))].map(group => {
        const choices = c.visible.filter(o => (o.group ?? "") === group).map(o => <option key={o.value} value={o.value}>{o.label}</option>);
        return group ? <optgroup key={group} label={group}>{choices}</optgroup> : choices;
      })}
    </select>
  </div>;
}
