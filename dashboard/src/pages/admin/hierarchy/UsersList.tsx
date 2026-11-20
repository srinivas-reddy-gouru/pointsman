import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronRight, KeyRound, Plus, Users } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Breadcrumbs, type Crumb } from "@/components/hierarchy/Breadcrumbs";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { CountCell, EditLimitsButton, LimitCell, NameCell, RollupFreshness, StatusChip } from "@/components/hierarchy/cells";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { useAuth } from "@/auth/AuthContext";
import { hierarchy, type UserRow } from "@/lib/hierarchy";
import { AddTeamDialog } from "@/components/hierarchy/AddTeamDialog";

/**
 * Admin › … › Users — the users under one app (drill level 3, the tier 1b adds). Same scale-ready
 * table as Apps; a row drills into that user's (attributed) keys. Per the Q5 ruling, the App's
 * primary drill lands HERE (the hierarchy's spine org→app→user→key); the app's STANDALONE keys
 * (1a's user_id-null service keys) get a clearly-labelled secondary link in this header, not a
 * co-equal drill off the App — so the mental model stays "one primary path down."
 */
export default function UsersList() {
  const { orgId = "", appId = "" } = useParams();
  const { me } = useAuth();
  const nav = useNavigate();
  const qc = useQueryClient();
  const [search, setSearch] = useState("");
  const [sort, setSort] = useState("");
  const [page, setPage] = useState(0);
  const [creating, setCreating] = useState(false);
  const [addingTeam, setAddingTeam] = useState(false);
  const [editing, setEditing] = useState<UserRow | null>(null);

  const isGlobalAdmin = me?.role === "ADMIN";
  const orgQ = useQuery({ queryKey: ["hier-org", orgId], queryFn: () => hierarchy.org(orgId), enabled: !!orgId });
  const appQ = useQuery({ queryKey: ["hier-app", appId], queryFn: () => hierarchy.app(appId) });
  const q = useQuery({
    queryKey: ["hier-users", appId, { page, search, sort }],
    queryFn: () => hierarchy.usersByApp(appId, { page, search, sort }),
    placeholderData: keepPreviousData,
  });

  const orgName = orgQ.data?.name ?? "...";
  const appName = appQ.data?.name ?? "...";
  const orgApps = `/admin-area/orgs/${orgId}/apps`;
  const crumbs: Crumb[] = isGlobalAdmin
    ? [{ label: "Organizations", to: "/admin-area/orgs" }, { label: orgName, to: orgApps }, { label: appName }, { label: "Users" }]
    : [{ label: orgName, to: orgApps, locked: true }, { label: appName }, { label: "Users" }];

  const columns: Column<UserRow>[] = [
    { key: "email", label: "User", sortKey: "email",
      render: (u) => <NameCell name={u.email ?? "(service account - no email)"} id={u.id} /> },
    { key: "keys", label: "Keys", align: "right", render: (u) => <CountCell n={u.keys_count} /> },
    { key: "limits", label: "Limits", render: (u) => <LimitCell eff={u.effective_limits} rollup={u.rollup} jobRan={!!q.data?.rollup_as_of} /> },
    { key: "edit", label: "", align: "right", render: (u) => <EditLimitsButton onEdit={() => setEditing(u)} /> },
    { key: "created", label: "Created", sortKey: "created_at",
      render: (u) => <span className="text-[12.5px] text-ink-soft">{u.created_at.slice(0, 10)}</span> },
    { key: "status", label: "Status", render: (u) => <StatusChip status={u.status} /> },
    { key: "drill", label: "", align: "right", render: () => <ChevronRight aria-hidden className="size-3.5 text-ink-faint" /> },
  ];

  if (q.isError) return <QueryProblem title="Could not load users" onRetry={() => void q.refetch()} />;

  return (
    <div className="mx-auto max-w-[1180px]">
      <Breadcrumbs crumbs={crumbs} />
      <div className="mb-5 flex items-end justify-between">
        <div>
          <PageTitle page="users" className="text-2xl font-semibold tracking-tight text-ink">Users</PageTitle>
          <p className="mt-1 text-[13.5px] text-ink-soft">
            Users under <b className="text-ink">{appName}</b> - the identities whose limits a key inherits.
          </p>
          <div className="mt-2"><RollupFreshness asOf={q.data?.rollup_as_of} staleWindow={q.data?.rollup_stale_window} /></div>
        </div>
        <div className="flex items-center gap-2">
          {/* the secondary path: app-level keys with no user (1a's standalone/service keys) */}
          <Button asChild variant="outline">
            <Link to={`/admin-area/orgs/${orgId}/apps/${appId}/keys`}>
              <KeyRound aria-hidden /> Standalone keys
            </Link>
          </Button>
          <Button variant="outline" onClick={() => setAddingTeam(true)}>
            <Users aria-hidden /> Add a team
          </Button>
          <Button onClick={() => setCreating(true)}><Plus aria-hidden /> New user</Button>
        </div>
      </div>

      <PaginatedTable
        data={q.data}
        isLoading={q.isLoading || q.isFetching}
        columns={columns}
        rowKey={(u) => u.id}
        onRowClick={(u) => nav(`/admin-area/orgs/${orgId}/apps/${appId}/users/${u.id}/keys`)}
        search={search} onSearch={setSearch} searchPlaceholder="Search users by email or id..."
        sort={sort} onSort={setSort}
        page={page} onPage={setPage}
        noun="users"
        empty={
          <div className="px-6 py-16 text-center">
            <h3 className="text-lg font-semibold text-ink">No users yet</h3>
            <p className="mx-auto mt-1.5 max-w-sm text-sm leading-relaxed text-ink-soft">
              A user is an end-user identity in this app whose limits its keys inherit. Add one, then attribute keys to it.
            </p>
            <Button className="mx-auto mt-4" onClick={() => setCreating(true)}><Plus aria-hidden /> New user</Button>
          </div>
        }
      />

      <CreateUserDialog open={creating} onOpenChange={setCreating} appId={appId}
        onCreated={() => { qc.invalidateQueries({ queryKey: ["hier-users", appId] }); setCreating(false); }} />

      <AddTeamDialog open={addingTeam} onOpenChange={setAddingTeam} appId={appId} appName={appName}
        existing={q.data?.items ?? []}
        onDone={() => qc.invalidateQueries({ queryKey: ["hier-users", appId] })} />

      {editing && (
        <LimitsEditor level="user" id={editing.id} name={editing.email ?? "(service account)"}
          onClose={() => setEditing(null)}
          onSaved={() => qc.invalidateQueries({ queryKey: ["hier-users", appId] })} />
      )}
    </div>
  );
}

function CreateUserDialog({ open, onOpenChange, appId, onCreated }: {
  open: boolean; onOpenChange: (o: boolean) => void; appId: string; onCreated: () => void;
}) {
  const [email, setEmail] = useState("");
  const create = useMutation({ mutationFn: () => hierarchy.createUser(appId, email.trim()), onSuccess: () => { setEmail(""); onCreated(); } });
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader><DialogTitle>New user</DialogTitle></DialogHeader>
        <form className="mt-2 space-y-4" onSubmit={(e) => { e.preventDefault(); if (email.trim()) create.mutate(); }}>
          <label className="block text-sm text-ink-soft">
            Email
            <Input className="mt-1.5" type="email" value={email} onChange={(e) => setEmail(e.target.value)}
              placeholder="dev@acme.com" aria-label="User email" autoFocus />
          </label>
          <div className="flex justify-end gap-2">
            <Button type="button" variant="ghost" onClick={() => onOpenChange(false)}>Cancel</Button>
            <Button type="submit" disabled={!email.trim() || create.isPending}>{create.isPending ? "Creating..." : "Create"}</Button>
          </div>
        </form>
      </DialogContent>
    </Dialog>
  );
}
