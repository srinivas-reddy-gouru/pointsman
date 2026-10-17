import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { scopes, type ScopeNode } from "@/lib/scopes";
import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "./CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";

/** Expands only one authorized level. Search traverses the server's path index and returns bounded matching rows. */
export function ScopeBrowser({ value, onSelect }: { value?: string; onSelect: (node: ScopeNode) => void }) {
  const root = useQuery({ queryKey: ["scope-root"], queryFn: scopes.root });
  const [parent, setParent] = useState<ScopeNode | null>(null);
  const current = parent ?? root.data;
  const path = useQuery({ queryKey: ["scope-path", current?.id], queryFn: () => scopes.path(current!.id), enabled: !!current });
  const c = useServerCollection(["scope-children", current?.id], (page, size, search) => scopes.children(current!.id, page, size, search), !!current);
  return <div className="space-y-3">
    <nav aria-label="Scope path" className="flex flex-wrap gap-2">{(path.data ?? (current ? [current] : [])).map(node =>
      <Button key={node.id} size="sm" variant="outline" onClick={() => setParent(node)}>{node.name}</Button>)}</nav>
    {current && <Button variant="outline" onClick={() => onSelect(current)}>Select {current.name}</Button>}
    <CollectionBrowser collection={c} label="scope levels" placeholder="Search descendants by name or slug" />
    {(root.isError || c.query.isError || path.isError) && <QueryProblem title="Could not load scope levels" onRetry={() => { void root.refetch(); void c.query.refetch(); void path.refetch(); }} />}
    <ul className="divide-y divide-hairline">{c.visible.map(node => <li key={node.id} className="flex flex-wrap items-center gap-2 py-2">
      <button type="button" data-testid={`scope-row-${node.slug}`} aria-pressed={value === node.id} className="min-w-0 flex-1 break-words text-left text-sm text-primary-deep" onClick={() => onSelect(node)}>{node.name} <span className="text-xs text-ink-faint">/{node.slug}</span></button>
      <Button size="sm" variant="outline" onClick={() => setParent(node)} aria-label={`Open ${node.name}`}>Open</Button>
    </li>)}</ul>
    {value && <p className="break-all text-xs text-ink-soft">Selected scope: {value}. Search and navigation keep this selection.</p>}
  </div>;
}
