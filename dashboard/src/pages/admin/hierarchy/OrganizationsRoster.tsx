import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronRight, Plus } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Breadcrumbs } from "@/components/hierarchy/Breadcrumbs";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { CountCell, EditLimitsButton, LimitCell, NameCell, RollupFreshness, StatusChip } from "@/components/hierarchy/cells";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { hierarchy, type OrgRow } from "@/lib/hierarchy";
import { orgs as orgsClient } from "@/lib/orgs";

/**
 * Admin › Organizations — the tenant roster (ADMIN root of the hierarchy drill). Server-paginated,
 * name-searched, sorted (name / created_at). Child counts are batched per page (not per-row);
 * Users is deferred to 1b. A row drills into that org's Apps.
 */
export default function OrganizationsRoster() {
  const nav = useNavigate();
  const qc = useQueryClient();
  const [search, setSearch] = useState("");
  const [sort, setSort] = useState("");   // server default: created_at desc
  const [page, setPage] = useState(0);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<OrgRow | null>(null);

  const q = useQuery({
    queryKey: ["hier-orgs", { page, search, sort }],
    queryFn: () => hierarchy.orgs({ page, search, sort }),
    placeholderData: keepPreviousData,
  });

  const columns: Column<OrgRow>[] = [
    { key: "name", label: "Organization", sortKey: "name", render: (o) => <NameCell name={o.name} id={o.id} /> },
    { key: "apps", label: "Apps", align: "right", render: (o) => <CountCell n={o.apps_count} /> },
    { key: "users", label: "Users", align: "right", render: (o) => <CountCell n={o.users_count} /> },
    { key: "keys", label: "Keys", align: "right", render: (o) => <CountCell n={o.keys_count} /> },
    { key: "limits", label: "Limits", render: (o) => <LimitCell eff={o.effective_limits} rollup={o.rollup} jobRan={!!q.data?.rollup_as_of} /> },
    { key: "edit", label: "", align: "right", render: (o) => (
      <span className="inline-flex gap-1.5">
        <EditLimitsButton onEdit={() => setEditing(o)} />
        {/* 16 Oct 2026: the tenant default model - the ADMIN's way in (a TENANT_ADMIN has it in Control) */}
        <button data-testid="model-defaults" onClick={(e) => { e.stopPropagation(); nav(`/admin-area/orgs/${o.id}/model-defaults`); }}
          className="inline-flex items-center rounded-lg border border-hairline bg-ground px-2.5 py-1 text-[11.5px] font-medium
                     text-ink-soft opacity-0 transition-opacity duration-(--duration-fast) hover:bg-surface hover:text-ink
                     group-hover:opacity-100 focus-visible:opacity-100">Model defaults</button>
      </span>) },
    { key: "created", label: "Created", sortKey: "created_at",
      render: (o) => <span className="text-[12.5px] text-ink-soft">{o.created_at.slice(0, 10)}</span> },
    { key: "status", label: "Status", render: (o) => <StatusChip status={o.status} /> },
    { key: "drill", label: "", align: "right", render: () => <ChevronRight aria-hidden className="size-3.5 text-ink-faint" /> },
  ];

  if (q.isError) return <QueryProblem title="Could not load organizations" onRetry={() => void q.refetch()} />;

  return (
    <div className="mx-auto max-w-[1180px]">
      <Breadcrumbs crumbs={[{ label: "Organizations" }]} />
      <div className="mb-5 flex items-end justify-between">
        <div>
          <PageTitle page="organizations" className="text-[23px] font-semibold tracking-tight text-ink">Organizations</PageTitle>
          <p className="mt-1 text-[13.5px] text-ink-soft">Every tenant on this gateway. Drill in to manage its apps and keys.</p>
          <div className="mt-2"><RollupFreshness asOf={q.data?.rollup_as_of} staleWindow={q.data?.rollup_stale_window} /></div>
        </div>
        <Button onClick={() => setCreating(true)}><Plus aria-hidden /> New organization</Button>
      </div>

      <PaginatedTable
        data={q.data}
        isLoading={q.isLoading || q.isFetching}
        columns={columns}
        rowKey={(o) => o.id}
        onRowClick={(o) => nav(`/admin-area/orgs/${o.id}/apps`)}
        search={search} onSearch={setSearch} searchPlaceholder="Search organizations by name or id..."
        sort={sort} onSort={setSort}
        page={page} onPage={setPage}
        noun="organizations"
        empty={
          <div className="px-6 py-16 text-center">
            <h3 className="text-lg font-semibold text-ink">No organizations yet</h3>
            <p className="mx-auto mt-1.5 max-w-sm text-sm leading-relaxed text-ink-soft">
              An organization is a tenant boundary - apps, users, and keys live under it. Create the first to begin.
            </p>
            <Button className="mx-auto mt-4" onClick={() => setCreating(true)}><Plus aria-hidden /> New organization</Button>
          </div>
        }
      />

      <CreateOrgDialog open={creating} onOpenChange={setCreating}
        onCreated={() => { qc.invalidateQueries({ queryKey: ["hier-orgs"] }); setCreating(false); }} />

      {editing && (
        <LimitsEditor level="org" id={editing.id} name={editing.name}
          onClose={() => setEditing(null)}
          onSaved={() => qc.invalidateQueries({ queryKey: ["hier-orgs"] })} />
      )}
    </div>
  );
}

function CreateOrgDialog({ open, onOpenChange, onCreated }: {
  open: boolean; onOpenChange: (o: boolean) => void; onCreated: () => void;
}) {
  const [name, setName] = useState("");
  const create = useMutation({ mutationFn: () => orgsClient.create(name.trim()), onSuccess: () => { setName(""); onCreated(); } });
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader><DialogTitle>New organization</DialogTitle></DialogHeader>
        <form className="mt-2 space-y-4" onSubmit={(e) => { e.preventDefault(); if (name.trim()) create.mutate(); }}>
          <label className="block text-sm text-ink-soft">
            Name
            <Input className="mt-1.5" value={name} onChange={(e) => setName(e.target.value)}
              placeholder="Acme Corp" aria-label="Organization name" autoFocus />
          </label>
          <div className="flex justify-end gap-2">
            <Button type="button" variant="ghost" onClick={() => onOpenChange(false)}>Cancel</Button>
            <Button type="submit" disabled={!name.trim() || create.isPending}>{create.isPending ? "Creating..." : "Create"}</Button>
          </div>
        </form>
      </DialogContent>
    </Dialog>
  );
}
