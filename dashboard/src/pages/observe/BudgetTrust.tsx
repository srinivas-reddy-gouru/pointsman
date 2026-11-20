import { useState } from "react";
import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { Link } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { operator } from "@/lib/operator";
import { PageTitle } from "@/components/workspace/PageTitle";
import { InventorySummary } from "@/components/workspace/InventorySummary";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";

export default function BudgetTrust() {
  const { me } = useAuth();
  const allowed = me?.role === "ADMIN";
  const [state, setState] = useState("");
  const c = useServerCollection(["budget-trust", me?.accountId, state], (page, size, search) => operator.trustPage(page, size, search, state), allowed);
  const q = c.query;
  if (!allowed) return <p role="alert">Budget trust requires a gateway administrator.</p>;
  return <div className="space-y-6">
    <header><PageTitle page="budget-trust">Budget trust</PageTitle><p className="text-sm text-ink-soft">Inspect the durable trust inventory before investigating budget-related refusals.</p></header>
    <div className="collection-toolbar flex flex-wrap items-center justify-between gap-3"><p className="max-w-2xl text-xs leading-6 text-ink-soft">A trusted row alone does not prove Redis is reachable or that requests can pass. This view reads recorded state; it never attests balances or opens a fence.</p><Button variant="outline" disabled={q.isFetching} onClick={() => void q.refetch()}>Refresh inventory</Button></div>
    <label className="block text-xs">Trust state<select className="studio-select ml-2" value={state} onChange={e => setState(e.target.value)}><option value="">All states</option>{["TRUSTED","FENCED","RECOVERING","UNINITIALIZED"].map(s => <option key={s}>{s}</option>)}</select></label>
    <CollectionBrowser collection={c} label="budget trust tags" />
    {q.isLoading && <QueryLoading label="Reading budget trust..." />}
    {q.isError && <QueryProblem title="Could not load budget trust" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && <>
      <InventorySummary items={[
        { label: "Recorded tags", value: q.data.inventory_total, note: "Durable inventory, not request throughput" },
        { label: "Fenced", value: q.data.fenced_total, note: "Needs investigation before recovery" },
        { label: "Recovering", value: q.data.recovering_total, note: "Recovery state, not an admission guarantee" },
      ]} />
      <div className="data-surface overflow-x-auto"><table className="console-table w-full text-left text-xs"><thead><tr><th>Budget tag</th><th>Generation</th><th>Trust state</th><th>Activation</th></tr></thead><tbody>{c.visible.map(row => <tr key={row.tag} className="border-t border-hairline"><td className="font-data">{row.tag}</td><td className="font-data">{row.generation}</td><td className={row.state === "FENCED" ? "text-danger" : "text-ink"}>{row.state}</td><td>{row.activation}</td></tr>)}</tbody></table></div>
      {!c.pending && c.visible.length === 0 && <p role="status">No budget trust rows were returned. This does not prove that budgets are enabled or healthy.</p>}
      <p className="text-xs text-ink-faint">Fetched {new Date(q.dataUpdatedAt).toLocaleTimeString()}. Manual refresh; no background polling.</p>
    </>}
    <section className="rounded-2xl border border-hairline bg-white p-6"><h2 className="font-semibold">Investigate before reopening</h2><ol className="mt-3 list-decimal space-y-2 pl-5 text-sm text-ink-soft"><li>Record the tag, generation and observed refusal.</li><li>Follow the budget recovery runbook and reconcile durable evidence.</li><li>Use the operator recovery procedure with reviewed balances and the expected generation.</li></ol><p className="mt-4 text-xs text-ink-faint">A one-click reset could reopen spending with unverified balances. Recovery stays an explicit operator operation.</p><Link className="mt-4 inline-block text-sm text-primary-deep" to="/observe/budget-usage">Inspect budget usage</Link><Link className="ml-4 text-sm text-primary-deep" to="/observe/recovery">Open recovery assistant</Link></section>
  </div>;
}
