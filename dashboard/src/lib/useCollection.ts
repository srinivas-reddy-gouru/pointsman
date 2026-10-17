import { useState } from "react";

/** Bounds DOM work; the existing API still returns the complete inventory. */
export function useCollection<T>(items: T[], describe: (item: T) => string, pageSize = 25) {
  const [search, setSearch] = useState("");
  const [requestedPage, setPage] = useState(0);
  const terms = search.toLocaleLowerCase().trim().split(/\s+/).filter(Boolean);
  const filtered = items.filter(item => {
    const text = describe(item).toLocaleLowerCase();
    return terms.every(term => text.includes(term));
  });
  const pages = Math.max(1, Math.ceil(filtered.length / pageSize));
  const page = Math.min(requestedPage, pages - 1);
  return { search, setSearch: (value: string) => { setSearch(value); setPage(0); },
    page, setPage, pages, total: items.length, count: filtered.length, pageSize,
    visible: filtered.slice(page * pageSize, (page + 1) * pageSize) };
}

