import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useMemo, useState } from "react";
import { useParams } from "react-router-dom";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronRight, Plus } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { ConfirmDialog } from "@/components/registry/ConfirmDialog";
import { KeyReveal } from "@/components/registry/KeyReveal";
import { KeyForm } from "@/pages/connect/KeyForm";
import { SendFirstRequest } from "@/pages/connect/SendFirstRequest";
import { Breadcrumbs, type Crumb } from "@/components/hierarchy/Breadcrumbs";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { LimitCell, ModelsSummary, RollupFreshness } from "@/components/hierarchy/cells";
import { KeyDetail } from "@/components/hierarchy/KeyDetail";
import { KeyResolutionSection } from "@/components/hierarchy/KeyResolutionSection";
import { LimitsEditor } from "@/components/control/LimitsEditor";
import { useAuth } from "@/auth/AuthContext";
import { hierarchy } from "@/lib/hierarchy";
import { keys as keysClient, type IssuedKey, type Key } from "@/lib/keys";
import { KindCell } from "@/components/keys/KindCell";
import { ClassifyDialog } from "@/components/keys/ClassifyDialog";
import { models as modelsClient } from "@/lib/registry";

/**
 * Admin › … › Keys — the drill LEAF, an app's keys. Reuses the actual Keys-page pieces (KeyForm,
 * KeyReveal, SendFirstRequest, ConfirmDialog, the keys client) but server-paginated and app-scoped,
 * so the list is scale-ready and the action cell no longer overflows (the prototype's one flaw).
 * The reveal-once contract is intact: a raw key lives only in React state, sent to no endpoint but
 * the real /v1 test call.
 */
export default function KeysLeaf() {
  const { orgId = "", appId = "", userId = "" } = useParams();
  // The leaf serves TWO parents: an app (standalone/service keys, user_id null) or a user
  // (attributed keys). The route's :userId presence is the discriminator.
  const parent: "app" | "user" = userId ? "user" : "app";
  const { me } = useAuth();
  const qc = useQueryClient();
  const [search, setSearch] = useState("");
  const [sort, setSort] = useState("");
  const [page, setPage] = useState(0);
  const [creating, setCreating] = useState(false);
  const [classifying, setClassifying] = useState<Key | null>(null);
  const [issued, setIssued] = useState<IssuedKey | null>(null);         // reveal-once, state ONLY
  const [testKey, setTestKey] = useState<{ raw?: string; allowed: string[] | null } | null>(null);
  const [revoking, setRevoking] = useState<Key | null>(null);
  const [detail, setDetail] = useState<Key | null>(null);               // the row → detail panel
  const [editingLimits, setEditingLimits] = useState<Key | null>(null); // Slice 2b — key limit editor

  const appQ = useQuery({ queryKey: ["hier-app", appId], queryFn: () => hierarchy.app(appId) });
  const orgQ = useQuery({ queryKey: ["hier-org", orgId], queryFn: () => hierarchy.org(orgId), enabled: !!orgId });
  const userQ = useQuery({ queryKey: ["hier-user", userId], queryFn: () => hierarchy.user(userId), enabled: parent === "user" });
  const modelQ = useQuery({ queryKey: ["models"], queryFn: modelsClient.list });
  const modelOptions = useMemo(
    () => (modelQ.data ?? []).filter((m) => m.enabled).map((m) => m.model_id), [modelQ.data]);

  const parentId = parent === "user" ? userId : appId;
  const q = useQuery({
    queryKey: ["hier-keys", parent, parentId, { page, search, sort }],
    queryFn: () => parent === "user"
      ? hierarchy.keysByUser(userId, { page, search, sort })
      : hierarchy.keysByApp(appId, { page, search, sort }),
    placeholderData: keepPreviousData,
  });
  const invalidate = () => qc.invalidateQueries({ queryKey: ["hier-keys", parent, parentId] });

  const rotate = useMutation({
    mutationFn: (k: Key) => keysClient.rotate(k.id),
    onSuccess: (fresh) => { invalidate(); setIssued(fresh); },
  });
  const revoke = useMutation({
    mutationFn: (k: Key) => keysClient.revoke(k.id),
    onSuccess: () => { invalidate(); setRevoking(null); },
  });

  const appName = appQ.data?.name ?? "...";
  const orgName = orgQ.data?.name ?? "...";
  const userEmail = userQ.data?.email ?? "...";
  const orgApps = `/admin-area/orgs/${orgId}/apps`;
  const appUsers = `/admin-area/orgs/${orgId}/apps/${appId}/users`;
  // The leaf label: "Keys" under a user; "Standalone keys" under an app (the un-attributed service keys).
  const leafLabel = parent === "user" ? "Keys" : "Standalone keys";
  // Root chain by role; then the app→users hop; then (for a user) the user; then the leaf.
  const rootChain: Crumb[] =
    me?.role === "ADMIN"
      ? [{ label: "Organizations", to: "/admin-area/orgs" }, { label: orgName, to: orgApps }, { label: appName, to: appUsers }]
      : me?.role === "TENANT_ADMIN"
        ? [{ label: orgName, to: orgApps, locked: true }, { label: appName, to: appUsers }]
        : [{ label: appName, to: appUsers, locked: true }];
  const crumbs: Crumb[] = parent === "user"
    ? [...rootChain, { label: userEmail }, { label: leafLabel }]
    : [...rootChain, { label: leafLabel }];

  const columns: Column<Key>[] = [
    { key: "key", label: "Key", render: (k) => (
      <div>
        <div className="font-data text-[12.5px] text-ink">{k.key_prefix}...</div>
        {k.label && <div className="mt-0.5 text-[11px] text-ink-faint">{k.label}</div>}
      </div>
    ) },
    // V34: whose the credential is - unclassified renders as ITSELF, never as service.
    { key: "kind", label: "Kind", render: (k) => <KindCell k={k} /> },
    // BOUNDED summary only — the full allow-list (may be thousands) lives in the detail panel.
    { key: "models", label: "Models", render: (k) => <ModelsSummary models={k.allowed_models} /> },
    // Slice 3c: Budget shows the spend bar against the key's effective, with the set→effective / divergence
    // context on line 2. RPM/TPM keep their own columns.
    { key: "budget", label: "Budget", render: (k) => <LimitCell eff={k.effective_limits ?? null} rollup={k.rollup} jobRan={!!q.data?.rollup_as_of} /> },
    { key: "rate", label: "RPM / TPM", align: "right", render: (k) =>
      <span className="font-data text-ink-soft">{k.rate_limit_rpm ?? "-"} / {k.rate_limit_tpm ?? "-"}</span> },
    { key: "expires", label: "Expires", render: (k) =>
      <span className="text-[12.5px] text-ink-soft">{k.expires_at ? new Date(k.expires_at).toLocaleDateString() : "never"}</span> },
    // V37 semantics: coarse to a window; null = NEVER used, a different story from long-unused
    { key: "last_used", label: "Last used", render: (k) =>
      <span className="text-[12.5px] text-ink-soft">
        {k.last_used_at ? new Date(k.last_used_at).toLocaleDateString() : "never used"}
      </span> },
    { key: "drill", label: "", align: "right", render: () => <ChevronRight aria-hidden className="size-3.5 text-ink-faint" /> },
  ];

  const header = (
    <div className="mb-5 flex items-end justify-between">
      <div>
        <PageTitle page="keys" className="text-2xl font-semibold tracking-tight text-ink">
          {parent === "user" ? "Keys" : "Standalone keys"}
        </PageTitle>
        <p className="mt-1 text-[13.5px] text-ink-soft">
          {parent === "user"
            ? <>Keys <b className="text-ink">attributed to {userEmail}</b> - they inherit the user's limits.</>
            : <>Service keys under <b className="text-ink">{appName}</b> with no user - scoped, budgeted, revocable.</>}
        </p>
        <div className="mt-2"><RollupFreshness asOf={q.data?.rollup_as_of} staleWindow={q.data?.rollup_stale_window} /></div>
      </div>
      {!issued && !testKey && <Button onClick={() => setCreating(true)}><Plus aria-hidden /> Create key</Button>}
    </div>
  );

  // reveal-once (create or rotate returned a raw key)
  if (issued) {
    return (
      <div className="mx-auto max-w-[1180px]">
        <Breadcrumbs crumbs={crumbs} />{header}
        <KeyReveal issued={issued} exampleModel={modelOptions[0]}
          onTest={(raw) => { setTestKey({ raw, allowed: issued.allowed_models }); setIssued(null); }}
          onDone={() => setIssued(null)} />
      </div>
    );
  }
  // the send-first-request payoff
  if (testKey) {
    return (
      <div className="mx-auto max-w-[1180px]">
        <Breadcrumbs crumbs={crumbs} />{header}
        <SendFirstRequest rawKey={testKey.raw} allowedModels={testKey.allowed}
          modelOptions={modelOptions} onClose={() => setTestKey(null)} />
      </div>
    );
  }

  if (q.isError) return <QueryProblem title="Could not load keys" onRetry={() => void q.refetch()} />;

  return (
    <div className="mx-auto max-w-[1180px]">
      <Breadcrumbs crumbs={crumbs} />{header}
      <PaginatedTable
        data={q.data}
        isLoading={q.isLoading || q.isFetching}
        columns={columns}
        rowKey={(k) => k.id}
        onRowClick={(k) => setDetail(k)}
        search={search} onSearch={setSearch} searchPlaceholder="Search keys by prefix or label..."
        sort={sort} onSort={setSort}
        page={page} onPage={setPage}
        noun="keys"
        empty={
          <div className="px-6 py-16 text-center">
            <h3 className="text-lg font-semibold text-ink">No keys yet</h3>
            <p className="mx-auto mt-1.5 max-w-sm text-sm leading-relaxed text-ink-soft">
              A virtual key is how this app reaches the gateway - scoped to models, budget, and rate limits. Create one to start.
            </p>
            <Button className="mx-auto mt-4" onClick={() => setCreating(true)}><Plus aria-hidden /> Create key</Button>
          </div>
        }
      />

      {classifying && (
        <ClassifyDialog keyRow={classifying} onClose={() => setClassifying(null)}
          onDone={() => { setClassifying(null); invalidate(); }} />
      )}

      <Dialog open={creating} onOpenChange={setCreating}>
        <DialogContent>
          <DialogHeader><DialogTitle>Create a key</DialogTitle></DialogHeader>
          <KeyForm orgId={orgId} appId={parent === "app" ? appId : undefined}
            userId={parent === "user" ? userId : undefined} modelOptions={modelOptions}
            onIssued={(k) => { setCreating(false); invalidate(); setIssued(k); }}
            onCancel={() => setCreating(false)} />
        </DialogContent>
      </Dialog>

      {/* the row → detail panel: full facts + the searchable/scrollable allow-list + actions */}
      <KeyDetail
        keyRow={detail}
        rotating={rotate.isPending}
        jobRan={!!q.data?.rollup_as_of}
        onClose={() => setDetail(null)}
        onTest={(k) => { setDetail(null); setTestKey({ allowed: k.allowed_models }); }}
        onRotate={(k) => { setDetail(null); rotate.mutate(k); }}
        onRevoke={(k) => { setDetail(null); setRevoking(k); }}
        onClassify={(k) => { setDetail(null); setClassifying(k); }}
        onEditLimits={(k) => { setDetail(null); setEditingLimits(k); }}
        resolution={detail && (
          <KeyResolutionSection keyId={detail.id}
            modelOptions={detail.allowed_models && detail.allowed_models.length > 0 ? detail.allowed_models : modelOptions}
            canEdit={me?.role === "ADMIN" || me?.role === "TENANT_ADMIN"} />
        )}
      />

      {editingLimits && (
        <LimitsEditor level="key" id={editingLimits.id} name={`${editingLimits.key_prefix}...`}
          onClose={() => setEditingLimits(null)} onSaved={invalidate} />
      )}

      <ConfirmDialog
        open={!!revoking}
        onOpenChange={(o) => { if (!o) setRevoking(null); }}
        title={`Revoke ${revoking?.key_prefix}...?`}
        description="Apps using this key stop working immediately. This can't be undone - rotate instead if you just need a fresh secret."
        confirmLabel="Revoke key"
        busy={revoke.isPending}
        onConfirm={() => revoking && revoke.mutate(revoking)}
      />
    </div>
  );
}
