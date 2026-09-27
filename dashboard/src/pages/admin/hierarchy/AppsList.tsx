import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronRight, Plus } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Breadcrumbs, type Crumb } from "@/components/hierarchy/Breadcrumbs";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { CountCell, EditLimitsButton, LimitCell, NameCell, RollupFreshness, StatusChip } from "@/components/hierarchy/cells";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { useAuth } from "@/auth/AuthContext";
import { hierarchy, type AppRow } from "@/lib/hierarchy";

/**
 * Admin › Apps — the apps under one org (drill level 2, and the TENANT_ADMIN root). Same scale-ready
 * table; a row drills into that app's Keys. The breadcrumb root carries the [your root] lock for a
 * TENANT_ADMIN (no Organizations link above them); an ADMIN gets the full Organizations › Org › Apps.
 */
export default function AppsList() {
  const { orgId = "" } = useParams();
  const { me } = useAuth();
  const nav = useNavigate();
  const qc = useQueryClient();
  const [search, setSearch] = useState("");
  const [sort, setSort] = useState("");
  const [page, setPage] = useState(0);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<AppRow | null>(null);

  const isGlobalAdmin = me?.role === "ADMIN";
  const orgQ = useQuery({ queryKey: ["hier-org", orgId], queryFn: () => hierarchy.org(orgId) });
  const q = useQuery({
    queryKey: ["hier-apps", orgId, { page, search, sort }],
    queryFn: () => hierarchy.apps(orgId, { page, search, sort }),
    placeholderData: keepPreviousData,
  });

  const orgName = orgQ.data?.name ?? "...";
  const crumbs: Crumb[] = isGlobalAdmin
    ? [{ label: "Organizations", to: "/admin-area/orgs" }, { label: orgName }, { label: "Apps" }]
    : [{ label: orgName, locked: true }, { label: "Apps" }];

  const columns: Column<AppRow>[] = [
    { key: "name", label: "App", sortKey: "name", render: (a) => <NameCell name={a.name} id={a.id} /> },
    { key: "members", label: "Access", render: (a) => <Link className="text-primary-deep text-xs" onClick={e => e.stopPropagation()} to={`/admin-area/members?app=${encodeURIComponent(a.id)}`}>Members</Link> },
    { key: "users", label: "Users", align: "right", render: (a) => <CountCell n={a.users_count} /> },
    { key: "keys", label: "Keys", align: "right", render: (a) => <CountCell n={a.keys_count} /> },
    { key: "limits", label: "Limits", render: (a) => <LimitCell eff={a.effective_limits} rollup={a.rollup} jobRan={!!q.data?.rollup_as_of} /> },
    { key: "edit", label: "", align: "right", render: (a) => <EditLimitsButton onEdit={() => setEditing(a)} /> },
    { key: "created", label: "Created", sortKey: "created_at",
      render: (a) => <span className="text-[12.5px] text-ink-soft">{a.created_at.slice(0, 10)}</span> },
    { key: "status", label: "Status", render: (a) => <StatusChip status={a.status} /> },
    { key: "drill", label: "", align: "right", render: () => <ChevronRight aria-hidden className="size-3.5 text-ink-faint" /> },
  ];

  if (q.isError) return <QueryProblem title="Could not load apps" onRetry={() => void q.refetch()} />;

  return (
    <div className="mx-auto max-w-[1180px]">
      <Breadcrumbs crumbs={crumbs} />
      <div className="mb-5 flex items-end justify-between">
        <div>
          <PageTitle page="apps" className="text-[23px] font-semibold tracking-tight text-ink">Apps</PageTitle>
          <p className="mt-1 text-[13.5px] text-ink-soft">
            Apps under <b className="text-ink">{orgName}</b>. Each app groups the users and keys of one product surface.
          </p>
          <div className="mt-2"><RollupFreshness asOf={q.data?.rollup_as_of} staleWindow={q.data?.rollup_stale_window} /></div>
        </div>
        <Button onClick={() => setCreating(true)}><Plus aria-hidden /> New app</Button>
      </div>

      <PaginatedTable
        data={q.data}
        isLoading={q.isLoading || q.isFetching}
        columns={columns}
        rowKey={(a) => a.id}
        onRowClick={(a) => nav(`/admin-area/orgs/${orgId}/apps/${a.id}/users`)}
        search={search} onSearch={setSearch} searchPlaceholder="Search apps by name or id..."
        sort={sort} onSort={setSort}
        page={page} onPage={setPage}
        noun="apps"
        empty={
          <div className="px-6 py-16 text-center">
            <h3 className="text-lg font-semibold text-ink">No apps yet</h3>
            <p className="mx-auto mt-1.5 max-w-sm text-sm leading-relaxed text-ink-soft">
              An app is a product surface within this org - a website, a mobile client, a batch job. Create one to scope its keys.
            </p>
            <Button className="mx-auto mt-4" onClick={() => setCreating(true)}><Plus aria-hidden /> New app</Button>
          </div>
        }
      />

      <CreateAppDialog open={creating} onOpenChange={setCreating} orgId={orgId}
        onCreated={() => { qc.invalidateQueries({ queryKey: ["hier-apps", orgId] }); setCreating(false); }} />

      {editing && (
        <LimitsEditor level="app" id={editing.id} name={editing.name}
          onClose={() => setEditing(null)}
          onSaved={() => qc.invalidateQueries({ queryKey: ["hier-apps", orgId] })} />
      )}
    </div>
  );
}

function CreateAppDialog({ open, onOpenChange, orgId, onCreated }: {
  open: boolean; onOpenChange: (o: boolean) => void; orgId: string; onCreated: () => void;
}) {
  const [name, setName] = useState("");
  const create = useMutation({ mutationFn: () => hierarchy.createApp(orgId, name.trim()), onSuccess: () => { setName(""); onCreated(); } });
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader><DialogTitle>New app</DialogTitle></DialogHeader>
        <form className="mt-2 space-y-4" onSubmit={(e) => { e.preventDefault(); if (name.trim()) create.mutate(); }}>
          <label className="block text-sm text-ink-soft">
            Name
            <Input className="mt-1.5" value={name} onChange={(e) => setName(e.target.value)}
              placeholder="Billing Service" aria-label="App name" autoFocus />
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
