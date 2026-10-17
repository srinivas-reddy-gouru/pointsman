import { useId, useState } from "react";
import { catalogPage, type CatalogScope } from "./catalog";
import { useServerCollection } from "./useRegistryPage";

/** Keys never enter a query-cache key. Every credential change gets a distinct cache scope. */
export function useCatalogPage(rawKey?: string, enabled = true, kind = "all", context?: CatalogScope) {
  const instance = useId();
  const [scope, setScope] = useState({ credential: rawKey, revision: 0 });
  const current = scope.credential === rawKey ? scope : { credential: rawKey, revision: scope.revision + 1 };
  if (scope !== current) setScope(current);
  const scopeKey = ["catalog-page", instance, current.revision, kind, context];
  const collection = useServerCollection(scopeKey, (page, size, search) =>
    catalogPage(page, size, search, rawKey, kind, context), enabled);
  return { ...collection, scopeKey };
}
