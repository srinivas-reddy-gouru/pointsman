import { useId, useState } from "react";
import { catalogPage } from "./catalog";
import { useServerCollection } from "./useRegistryPage";

/** Keys never enter a query-cache key. Every credential change gets a distinct cache scope. */
export function useCatalogPage(rawKey?: string, enabled = true) {
  const instance = useId();
  const [scope, setScope] = useState({ credential: rawKey, revision: 0 });
  const current = scope.credential === rawKey ? scope : { credential: rawKey, revision: scope.revision + 1 };
  if (scope !== current) setScope(current);
  const scopeKey = ["catalog-page", instance, current.revision];
  const collection = useServerCollection(scopeKey, (page, size, search) =>
    catalogPage(page, size, search, rawKey), enabled);
  return { ...collection, scopeKey };
}
