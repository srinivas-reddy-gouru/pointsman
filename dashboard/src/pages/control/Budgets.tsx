import { useSetupJourney } from "@/lib/setupJourney";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { Link } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { control } from "@/lib/control";
import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { hierarchy } from "@/lib/hierarchy";
import { ConfigCard } from "@/components/control/ConfigEntry";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { Button } from "@/components/ui/button";
import { ArrowRight } from "lucide-react";

/**
 * Control › Budgets & limits — three layers, honestly separated (P5a):
 *  1. engine globals — gateway config, read-only with badges (refreshable, mostly);
 *  2. ORG limits — DB-truth, so THIS page's one real editor (five fields, the full truth;
 *     changes audit and bite immediately via the identity-cache fan-out);
 *  3. per-key limits — DB-truth too, already editable on the Keys page (linked, not duplicated).
 */
export default function ControlBudgets() {
  const qc = useQueryClient();
  const guide = useSetupJourney();
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  const collection = useServerCollection(["budget-organizations"], async (page, size, search) => { const p = await hierarchy.orgs({ page, size, search }); return { ...p, total: p.total_items }; });
  const orgList = collection.query;
  const [editing, setEditing] = useState<{ id: string; name: string } | null>(null);

  if (q.isError) return <QueryProblem title="Could not load budgets" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading budgets..." />;

  return (
    <div className="space-y-5">
      <header>
        <Link to="/control/readiness" className="text-sm text-primary-deep">Operational readiness</Link>
        <PageTitle page="budgets" className="text-2xl font-semibold tracking-tight text-ink">Budgets &amp; limits</PageTitle>
        <p className="mt-1 max-w-2xl text-sm text-ink-soft">
          Gateway-wide ceilings (shared deployment configuration), per-organization limits
          (editable here - they're database truth), and per-key limits
          (on <Link to="/connect/keys" className="font-medium text-primary-deep hover:underline">API keys</Link>).
          Application and user constraints may also apply. A request must pass every applicable constraint; different windows stay separate.
        </p>
        <Button asChild variant="outline" size="sm" className="mt-3"><Link to="/control/studio?area=budgets">Try a spending scenario<ArrowRight aria-hidden /></Link></Button>
      </header>

      <p className="text-sm leading-6"><Link className="underline" to="/connect/start" onClick={() => guide?.choose("budget")}>Understand shared budgets</Link>: review separate scope ceilings, inherited rules, windows and existing refusal evidence. No request is sent by the recipe.</p>
      <ConfigCard title="Organization limits - the editable layer">
        <CollectionBrowser collection={collection} label="organization limits" />
        {orgList.isError ? <QueryProblem title="Could not load organization limits" onRetry={() => void orgList.refetch()} />
          : !orgList.data ? <QueryLoading label="Loading organization limits..." /> : (
          <RegistryTable head={
            <><Th>Organization</Th><Th className="text-right">RPM</Th><Th className="text-right">TPM</Th>
              <Th className="text-right">Budget</Th><Th className="text-right">Concurrency</Th>
              <Th>Window</Th><Th /></>
          }>
            {orgList.data.items.map((o) => (
              <tr key={o.id}>
                <Td><span className="text-[13px] font-medium text-ink">{o.name}</span></Td>
                <Td className="text-right font-data text-xs">{cap(o.rpm_limit)}</Td>
                <Td className="text-right font-data text-xs">{cap(o.tpm_limit)}</Td>
                <Td className="text-right font-data text-xs">{o.max_budget == null ? uncapped() : `$${o.max_budget}`}</Td>
                <Td className="text-right font-data text-xs">{cap(o.concurrency_limit)}</Td>
                <Td><span className="font-data text-xs text-ink-soft">{o.budget_window ?? "MONTHLY"}</span></Td>
                <Td className="text-right">
                  <Button variant="outline" size="sm" data-testid={`edit-limits-${o.name}`}
                    onClick={() => setEditing(o)}>Edit limits</Button>
                </Td>
              </tr>
            ))}
          </RegistryTable>
        )}
      </ConfigCard>

      <ConfigCard title="Engine globals - gateway config" entries={q.data.budgets} />

      {editing && (
        <LimitsEditor level="org" id={editing.id} name={editing.name}
          onClose={() => setEditing(null)}
          onSaved={() => qc.invalidateQueries({ queryKey: ["budget-organizations"] })} />
      )}
    </div>
  );
}

function cap(v: number | null) {
  return v == null ? uncapped() : String(v);
}
function uncapped() {
  return <span className="text-ink-faint">uncapped</span>;
}
