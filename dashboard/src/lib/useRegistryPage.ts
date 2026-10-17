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
    queryFn: async () => {
      const result = await load(page, pageSize, requestedSearch);
      if (!result || !Array.isArray(result.items) || !Number.isSafeInteger(result.total) || result.total < 0 || result.items.length > pageSize) {
        throw new Error("The server returned an invalid or unbounded inventory page.");
      }
      return result;
    }, enabled: enabled && !waiting,
    // Preserve the controls while this scope fetches another page/filter, but never render old rows.
    placeholderData:(previous,previousQuery)=>JSON.stringify(previousQuery?.queryKey.slice(0,key.length))===identity?previous:undefined,
  });
  const count = query.isPlaceholderData ? 0 : query.data?.total ?? 0;
  const pages = Math.max(1, Math.ceil(count / pageSize));
  if (query.data && !query.isPlaceholderData && page >= pages) setState({ ...current, page: pages - 1 });
  return { query, search, setSearch: (value: string) => setState({ ...current, search: value, page: 0 }),
    page, setPage: (value: number) => setState({ ...current, page: value }), pageSize, count, total: count, pages, countKnown: query.isSuccess && !waiting && !query.isPlaceholderData, pending: query.isPending || waiting || query.isPlaceholderData,
    visible: (waiting || query.isPlaceholderData ? [] : query.data?.items ?? []) as P["items"] };
}

export function useRegistryPage<T>(key: string, load: (page: number, size: number, search: string) => Promise<RegistryPage<T>>, enabled = true, pageSize = 25) {
  return useServerCollection([key], load, enabled, pageSize);
}
