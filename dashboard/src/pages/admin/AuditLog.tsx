import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useAuth } from "@/auth/AuthContext";
import { operator } from "@/lib/operator";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";

export default function AuditLog() {
  const { me } = useAuth();
  const allowed = me?.role === "ADMIN";
  const [target, setTarget] = useState("");
  const [since, setSince] = useState("");
  const [filter, setFilter] = useState({ target: "", since: "", page: 0 });
  const q = useQuery({ queryKey: ["operator-audit", filter], queryFn: () => operator.audit(filter), enabled: allowed });
  if (!allowed) return <p role="alert">Audit history requires a gateway administrator.</p>;
  return <div className="space-y-6">
    <header><PageTitle page="audit">Audit history</PageTitle><p className="text-sm text-ink-soft">Who changed the control plane, what they changed, and when. Newest events first.</p></header>
    <form className="collection-toolbar flex flex-wrap items-end gap-3" onSubmit={(e) => {
      e.preventDefault(); setFilter({ target: target.trim(), since: since ? new Date(since).toISOString() : "", page: 0 });
    }}>
      <label className="text-xs">Target ID<input className="studio-select mt-2 block" value={target} onChange={(e) => setTarget(e.target.value)} placeholder="Exact target ID" /></label>
      <label className="text-xs">Since (your local time)<input type="datetime-local" className="studio-select mt-2 block" value={since} onChange={(e) => setSince(e.target.value)} /></label>
      <Button type="submit">Apply filters</Button><Button type="button" variant="outline" onClick={() => void q.refetch()} disabled={q.isFetching}>Refresh</Button>
    </form>
    {q.isLoading && <QueryLoading label="Reading audit history..." />}
    {q.isError && <QueryProblem title="Could not load audit history" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && <>
      <div className="data-surface overflow-x-auto"><table className="console-table w-full text-left text-xs"><thead><tr><th>When</th><th>Actor / action</th><th>Target</th><th>Recorded details</th></tr></thead><tbody>
        {q.data.map(row => <tr key={row.id} className="border-t border-hairline align-top">
          <td className="whitespace-nowrap"><time dateTime={row.occurred_at}>{new Date(row.occurred_at).toLocaleString()}</time></td>
          <td><strong className="block font-medium">{row.actor}</strong><span className="mt-1 block font-data">{row.action}</span></td>
          <td><span>{row.target_type}</span><code className="mt-1 block max-w-56 break-all">{row.target_id}</code></td>
          <td><details><summary className="cursor-pointer text-primary-deep">Inspect event</summary><pre className="mt-2 max-w-md overflow-auto rounded-lg bg-surface p-3">{JSON.stringify(row.detail, null, 2)}</pre><p className="mt-2 break-all text-ink-faint">Event {row.id}</p></details></td>
        </tr>)}
      </tbody></table></div>
      {q.data.length === 0 && <p role="status" className="rounded-xl border border-dashed border-hairline bg-white p-8 text-sm">No audit events in this result. Try an earlier time or clear the target filter.</p>}
      <div className="flex flex-wrap items-center gap-3 text-xs"><Button variant="outline" disabled={filter.page === 0 || q.isFetching} onClick={() => setFilter(f => ({ ...f, page: f.page - 1 }))}>Previous</Button><span>Page {filter.page + 1} | {q.data.length} events</span><Button variant="outline" disabled={q.data.length < 50 || q.isFetching} onClick={() => setFilter(f => ({ ...f, page: f.page + 1 }))}>Next</Button><span className="text-ink-faint">New events can shift pages. The API does not report a total.</span></div>
    </>}
  </div>;
}
