import { useDebouncedValue } from "./useDebouncedValue";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { RegistryPage } from "./registry";

/** Query identity includes scope, filters and page: late responses cannot replace a new view. */
export function useServerCollection<P extends { items: unknown[]; total: number }>(
  key: readonly unknown[], load: (page: number, size: number, search: string) => Promise<P>, enabled = true, pageSize = 25,
) {
  const identity = JSON.stringify(key);
  const [state, setState] = useState({ identity, search: "", page: 0 });
  const current = state.identity === identity ? state : { identity, search: "", page: 0 };
  if (state.identity !== identity) setState(current);
  const { search, page } = current;
  const requestedSearch = useDebouncedValue(search);
  const waiting = requestedSearch !== search;
  const query = useQuery({ queryKey: [...key, "page", page, pageSize, requestedSearch],
    queryFn: () => load(page, pageSize, requestedSearch), enabled: enabled && !waiting });
  const count = query.data?.total ?? 0;
  const pages = Math.max(1, Math.ceil(count / pageSize));
  if (query.data && page >= pages) setState({ ...current, page: pages - 1 });
  return { query, search, setSearch: (value: string) => setState({ ...current, search: value, page: 0 }),
    page, setPage: (value: number) => setState({ ...current, page: value }), pageSize, count, total: count, pages, countKnown: query.isSuccess && !waiting, pending: query.isPending || waiting,
    visible: (waiting ? [] : query.data?.items ?? []) as P["items"] };
}

export function useRegistryPage<T>(key: string, load: (page: number, size: number, search: string) => Promise<RegistryPage<T>>, enabled = true, pageSize = 25) {
  return useServerCollection([key], load, enabled, pageSize);
}
