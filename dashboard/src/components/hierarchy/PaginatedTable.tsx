import { ChevronDown, ChevronUp, Search } from "lucide-react";
import { Input } from "@/components/ui/input";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";

/**
 * Slice 1a — the scale-ready list surface, extracted from the Requests page's pager so every
 * hierarchy level (orgs / apps / keys) is server-paginated the same way: a search box, sortable
 * headers (only the index-backed columns the probe proved), Prev/Next + page N/M, an "N total",
 * the {@code server-paginated · index-backed} honesty chip, and the empty / loading (keep-previous-
 * data dim) / no-match states. Wraps the density-rule table treatment (RegistryTable's look).
 *
 * The one thing this component refuses to do: render a client-side list. It always shows a bounded
 * page and drives page/search/sort back to the server — the whole point of the slice.
 */

export interface Column<T> {
  /** Stable react key for the column. */
  key: string;
  label: React.ReactNode;
  /** Wire sort field (e.g. "created_at") — present ⇒ the header is a sort toggle. Omit for
   *  un-sortable columns (counts, actions): the probe proved only these are index-backed. */
  sortKey?: string;
  align?: "left" | "right";
  headClassName?: string;
  cellClassName?: string;
  render: (row: T) => React.ReactNode;
}

export interface PageData<T> {
  items: T[];
  page: number;
  size: number;
  total_items: number;
  total_pages: number;
  // Slice 3c (rollup lists only) — when the spend on this page was computed, and the displayed window's
  // start when it's behind the current wall-clock window (a stale, no-traffic window). Omitted otherwise.
  rollup_as_of?: string | null;
  rollup_stale_window?: string | null;
}

interface Props<T> {
  data?: PageData<T>;
  isLoading: boolean;
  columns: Column<T>[];
  rowKey: (row: T) => string;
  onRowClick?: (row: T) => void;
  search: string;
  onSearch: (s: string) => void;
  searchPlaceholder: string;
  /** Wire sort, e.g. "-created_at" (desc) / "name" (asc) / "" (server default). */
  sort: string;
  onSort: (s: string) => void;
  page: number;
  onPage: (p: number) => void;
  /** Shown when the list is genuinely empty (no rows, no active search). */
  empty: React.ReactNode;
  /** Noun for the no-match copy, e.g. "apps". */
  noun: string;
  /** Optional controls rendered at the START of the toolbar, before the search box (e.g. an entity-type
   *  switcher + filter chips). Omitted by every 1a/1b/2b consumer, so their toolbar is unchanged. */
  toolbarStart?: React.ReactNode;
}

export function PaginatedTable<T>({
  data, isLoading, columns, rowKey, onRowClick,
  search, onSearch, searchPlaceholder, sort, onSort, page, onPage, empty, noun, toolbarStart,
}: Props<T>) {
  const items = data?.items ?? [];
  const total = data?.total_items ?? 0;
  const totalPages = data?.total_pages ?? 0;
  const from = total === 0 ? 0 : page * (data?.size ?? 25) + 1;
  const to = Math.min(from + items.length - 1, total);

  function toggleSort(col: Column<T>) {
    if (!col.sortKey) return;
    // asc → desc → default(server), matching the prototype's caret cycle
    if (sort === col.sortKey) onSort("-" + col.sortKey);
    else if (sort === "-" + col.sortKey) onSort("");
    else onSort(col.sortKey);
    onPage(0);
  }
  const dir = (col: Column<T>) =>
    !col.sortKey ? null : sort === col.sortKey ? "asc" : sort === "-" + col.sortKey ? "desc" : null;

  const initialLoading = isLoading && !data;

  return (
    <div>
      {/* toolbar */}
      <div className="collection-toolbar mb-3 flex flex-wrap items-center gap-x-3 gap-y-2">
        {toolbarStart}
        {searchPlaceholder && <div className="relative max-w-[340px] flex-1">
          <Search aria-hidden className="pointer-events-none absolute left-3 top-1/2 size-[15px] -translate-y-1/2 text-ink-faint" />
          <Input
            value={search}
            onChange={(e) => { onSearch(e.target.value); onPage(0); }}
            placeholder={searchPlaceholder}
            aria-label={searchPlaceholder}
            className="h-9 pl-9"
          />
        </div>}
        <span className="ml-auto text-xs text-ink-faint" data-testid="page-count">
          {total === 0 ? "0" : `${from.toLocaleString()}-${to.toLocaleString()}`} of {total.toLocaleString()}
        </span>
      </div>

      {/* table card */}
      <div className="data-surface relative overflow-hidden rounded-(--radius-card) border border-hairline">
        {isLoading && data && <div aria-hidden className="pointer-events-none absolute inset-x-0 top-0 z-10 h-0.5 animate-pulse bg-primary/40" />}
        {initialLoading ? (
          <div role="status" className="p-6 text-sm text-ink-soft">Loading {noun}...</div>
        ) : total === 0 ? (
          search.trim()
            ? <NoMatch search={search} noun={noun} />
            : <div>{empty}</div>
        ) : (
          <div className={cn("overflow-x-auto", isLoading && "opacity-55 transition-opacity")}>
            <table className="console-table w-full border-collapse text-[13.5px]">
              <thead>
                <tr className="border-b border-hairline bg-surface text-left">
                  {columns.map((c) => {
                    const d = dir(c);
                    return (
                      <th key={c.key}
                        className={cn("px-4 py-2.5 text-[11px] font-medium uppercase tracking-[0.06em] text-ink-faint",
                          c.align === "right" && "text-right",
                          c.sortKey && "cursor-pointer select-none hover:text-ink-soft",
                          c.headClassName)}
                        aria-sort={d === "asc" ? "ascending" : d === "desc" ? "descending" : undefined}>
                        {c.sortKey ? <button type="button" className="inline-flex items-center gap-1.5 py-1 text-inherit uppercase tracking-inherit" onClick={() => toggleSort(c)}>
                          {c.label}{d && (d === "asc" ? <ChevronUp aria-hidden className="size-3" /> : <ChevronDown aria-hidden className="size-3" />)}
                        </button> : c.label}
                      </th>
                    );
                  })}
                  {onRowClick && <th scope="col"><span className="sr-only">Details</span></th>}
                </tr>
              </thead>
              <tbody className="divide-y divide-hairline bg-ground">
                {items.map((row) => (
                  <tr key={rowKey(row)}
                    data-testid="hier-row"
                    className={cn("group transition-colors duration-(--duration-fast) ease-(--ease-out)",
                      onRowClick && "cursor-pointer hover:bg-surface/70")}
                    onClick={onRowClick ? () => onRowClick(row) : undefined}>
                    {columns.map((c) => (
                      <td key={c.key} className={cn("px-4 py-3 align-middle", c.align === "right" && "text-right", c.cellClassName)}>
                        {c.render(row)}
                      </td>
                    ))}
                    {onRowClick && <td className="px-4 py-3"><Button variant="ghost" size="sm" aria-label={`View ${noun} ${rowKey(row)}`}
                      onClick={(event) => { event.stopPropagation(); onRowClick(row); }}>View</Button></td>}
                  </tr>
                ))}
              </tbody>
            </table>

            {totalPages > 1 && (
              <div className="flex items-center justify-between border-t border-hairline bg-ground px-4 py-2.5">
                <span className="font-data text-xs text-ink-faint">{total.toLocaleString()} total</span>
                <div className="flex items-center gap-3">
                  <Button variant="outline" size="sm" disabled={page === 0} onClick={() => onPage(page - 1)}>Prev</Button>
                  <span className="font-data text-xs text-ink-soft">page {page + 1} / {totalPages}</span>
                  <Button variant="outline" size="sm" disabled={page >= totalPages - 1} onClick={() => onPage(page + 1)}>Next -&gt;</Button>
                </div>
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

function NoMatch({ search, noun }: { search: string; noun: string }) {
  return (
    <div className="px-6 py-16 text-center">
      <h3 className="text-lg font-semibold text-ink">No matches</h3>
      <p className="mx-auto mt-1.5 max-w-sm text-sm leading-relaxed text-ink-soft">
        Nothing in {noun} matches "{search.trim()}". Search ran server-side across every row - try a
        different name or id.
      </p>
    </div>
  );
}
