import type { useCollection } from "@/lib/useCollection";
import { Search } from "lucide-react";
import { Button } from "@/components/ui/button";

type CollectionControls = Omit<ReturnType<typeof useCollection>, "visible" | "setPage"> & { setPage: (page: number) => void; countKnown?: boolean; pending?: boolean };
export function CollectionBrowser({ collection: c, label, placeholder, hideSearch = false }: {
  collection: CollectionControls; label: string; placeholder?: string; hideSearch?: boolean;
}) {
  return <div className="collection-browser">
    {!hideSearch && <label className="collection-search"><Search size={16} aria-hidden />
      <span className="sr-only">Search {label}</span>
      <input type="search" value={c.search} onChange={e => c.setSearch(e.target.value)}
        placeholder={placeholder ?? `Search ${label}`} />
    </label>}
    <div className="flex flex-wrap items-center gap-2">
      <span className="text-xs text-ink-soft" role="status">{c.countKnown === false ? (c.pending ? "Reading inventory..." : "Count unavailable") : c.count === 0 ? "No matches" : `${c.page * c.pageSize + 1}-${Math.min((c.page + 1) * c.pageSize, c.count)} of ${c.count.toLocaleString()}`}<span className="sr-only"> {label}</span></span>
      {c.search && <Button type="button" variant="ghost" size="sm" onClick={() => c.setSearch("")}>Clear search</Button>}
      <Button type="button" variant="outline" size="sm" aria-label={`Previous ${label} page`} disabled={c.page === 0 || c.pending} onClick={() => c.setPage(c.page - 1)}>Previous</Button>
      <Button type="button" variant="outline" size="sm" aria-label={`Next ${label} page`} disabled={c.page + 1 >= c.pages || c.pending} onClick={() => c.setPage(c.page + 1)}>Next</Button>
    </div>
  </div>;
}
