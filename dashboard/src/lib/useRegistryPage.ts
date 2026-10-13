import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import type { RegistryPage } from "./registry";

/** Page identity is part of the query key: late responses cannot replace a newer search. */
export function useRegistryPage<T>(key: string, load: (page: number, size: number, search: string) => Promise<RegistryPage<T>>, enabled = true, pageSize = 25) {
  const [search, setSearchValue] = useState("");
  const [page, setPage] = useState(0);
  const query = useQuery({ queryKey: [key, "page", page, pageSize, search],
    queryFn: () => load(page, pageSize, search), enabled });
  const count = query.data?.total ?? 0;
  const pages = Math.max(1, Math.ceil(count / pageSize));
  if (query.data && page >= pages) setPage(pages - 1);
  return { query, search, setSearch: (value: string) => { setSearchValue(value); setPage(0); },
    page, setPage, pageSize, count, total: count, pages,
    visible: query.data?.items ?? [] };
}
