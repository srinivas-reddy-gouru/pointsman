import { OrganizationPicker } from "@/components/workspace/OrganizationPicker";
import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { usePersistedState, ORG_KEY } from "@/lib/usePersistedState";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Badge } from "@/components/ui/badge";
import { KindCell } from "@/components/keys/KindCell";
import { ClassifyDialog } from "@/components/keys/ClassifyDialog";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { ConfirmDialog } from "@/components/registry/ConfirmDialog";
import { KeyReveal } from "@/components/registry/KeyReveal";
import { KeyForm } from "@/pages/connect/KeyForm";
import { SendFirstRequest } from "@/pages/connect/SendFirstRequest";
import { useAuth } from "@/auth/AuthContext";
import { keys, type IssuedKey, type Key } from "@/lib/keys";
import { orgs } from "@/lib/orgs";
import { useCatalogPage } from "@/lib/useCatalogPage";

/**
 * Connect → API keys. Lists the caller's org keys (prefix only), issues new ones (raw key
 * revealed ONCE), rotates (new raw key once), revokes. The reveal and the "Send first request"
 * payoff are the two places a raw key ever exists — both only in React state, never persisted.
 */
export default function Keys() {
  const { me } = useAuth();
  const qc = useQueryClient();

  // org resolution: TENANT_ADMIN uses its own org; a global ADMIN (orgId=null) picks one.
  const orgList = useQuery({ queryKey: ["orgs"], queryFn: orgs.first, enabled: me?.orgId == null });
  const [pickedOrg, setPickedOrg] = usePersistedState<string | null>(ORG_KEY, null);
  const orgId = me?.orgId ?? pickedOrg ?? (orgList.data && orgList.data[0]?.id) ?? null;

  const catalog = useCatalogPage(undefined,!!orgId,"all",{ orgId: orgId ?? undefined });
  const modelOptions = catalog.visible.map(m => m.id);

  const [onlyUnclassified, setOnlyUnclassified] = useState(false);
  const collection = useServerCollection(["keys", orgId, onlyUnclassified],
    (page, size, search) => keys.page(orgId!, page, size, search, onlyUnclassified), !!orgId);
  const list = collection.query;

  const [creating, setCreating] = useState(false);
  const [classifying, setClassifying] = useState<Key | null>(null);
  const [issued, setIssued] = useState<IssuedKey | null>(null);   // the once-only raw key, in state ONLY
  const [testKey, setTestKey] = useState<{ raw?: string; allowed: string[] | null } | null>(null);
  const [revoking, setRevoking] = useState<Key | null>(null);

  const rotate = useMutation({
    mutationFn: (k: Key) => keys.rotate(k.id),
    onSuccess: (fresh) => { qc.invalidateQueries({ queryKey: ["keys", orgId] }); setIssued(fresh); },
  });
  const revoke = useMutation({
    mutationFn: (k: Key) => keys.revoke(k.id),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["keys", orgId] }); setRevoking(null); },
  });

  // ── no org yet (fresh global-ADMIN self-host) ──
  if (me?.orgId == null && orgList.isSuccess && (orgList.data?.length ?? 0) === 0) {
    return (
      <div>
        <Header onAdd={() => {}} hideAdd />
        <NoOrg onCreated={(id) => { qc.invalidateQueries({ queryKey: ["orgs"] }); setPickedOrg(id); }} />
      </div>
    );
  }
  if (orgList.isError && !orgId) return <QueryProblem title="Could not load organizations" onRetry={() => void orgList.refetch()} />;
  if (!orgId) return <QueryLoading label="Loading organizations..." />;

  // ── the reveal moment (create or rotate just returned a raw key) ──
  if (issued) {
    return (
      <div>
        <Header onAdd={() => {}} hideAdd />
        <div className="mt-6">
          <KeyReveal
            issued={issued}
            exampleModel={modelOptions[0]}
            onTest={(raw) => { setTestKey({ raw, allowed: issued.allowed_models }); setIssued(null); }}
            onDone={() => setIssued(null)}
          />
        </div>
      </div>
    );
  }

  // ── the payoff (from the reveal, or "Test this key" on a row) ──
  if (testKey) {
    return (
      <div>
        <Header onAdd={() => {}} hideAdd />
        <div className="mt-6">
          <SendFirstRequest
            rawKey={testKey.raw}
            allowedModels={testKey.allowed}
            modelOptions={modelOptions}
            onClose={() => setTestKey(null)}
          />
        </div>
      </div>
    );
  }

  const rows = collection.visible;
  // The debt, countable (V34): unclassified keys predate the personal/service distinction and
  // stay unprotected until classified - the count-that-filters keeps that visible.
  const unclassifiedCount = list.isSuccess ? list.data.unclassified_total : undefined;


  return (
    <div>
      <Header onAdd={() => setCreating(true)} />

      {me?.orgId == null && <OrganizationPicker value={orgId ?? ""} onChange={setPickedOrg} />}
      <CollectionBrowser collection={collection} label="API keys" placeholder="Search key prefix or label" />
      {list.isLoading && <QueryLoading label="Loading API keys..." />}
      {list.isError && <QueryProblem title="Could not load API keys" onRetry={() => void list.refetch()} />}
      {((unclassifiedCount ?? 0) > 0 || onlyUnclassified) && (
        <div data-testid="unclassified-bar"
          className="mt-6 flex items-center justify-between gap-3 rounded-control border border-warn/30 bg-warn/5 px-3 py-2.5">
          <p className="text-[12.5px] text-ink-soft">
            <b className="text-ink">{unclassifiedCount === undefined ? "Unclassified count unavailable" : `${unclassifiedCount} key${unclassifiedCount === 1 ? " is" : "s are"} unclassified`}</b>: issued
            before keys said whose they are, so nobody was asked. A personal key stops working when its
            owner's account is disabled; a service key does not. Classify them so offboarding reaches the
            right keys.
          </p>
          <Button variant="outline" size="sm" onClick={() => setOnlyUnclassified((v) => !v)}>
            {onlyUnclassified ? "Show all" : "Show unclassified only"}
          </Button>
        </div>
      )}

      {list.isSuccess && !list.isError && (rows.length === 0 ? (
        <AuroraWash className="mt-6 flex min-h-[50vh] items-center justify-center rounded-(--radius-card) border border-hairline">
          <div className="max-w-md px-8 py-16 text-center">
            <h2 className="text-2xl font-semibold tracking-tight text-ink">{collection.search || onlyUnclassified ? "No matching keys" : "No keys yet"}</h2>
            <p className="mt-2 text-sm leading-relaxed text-ink-soft">
              A virtual key is how your apps reach the gateway - scoped to the models, budget, and
              rate limits you choose. Create one, then send your first request.
            </p>
            <Button className="mt-6" onClick={() => setCreating(true)}><Plus aria-hidden /> Create a key</Button>
          </div>
        </AuroraWash>
      ) : (
        <RegistryTable className="mt-6" head={
          <><Th>Key</Th><Th>Kind</Th><Th>Models</Th><Th className="text-right">Budget</Th><Th className="text-right">RPM / TPM</Th><Th>Expires</Th><Th>Last used</Th><Th /></>
        }>
          {rows.map((k) => (
            <tr key={k.id} className="hover:bg-surface/50">
              <Td>
                <div className="font-data text-ink">{k.key_prefix}...</div>
                {k.label && <div className="text-xs text-ink-faint">{k.label}</div>}
              </Td>
              <Td><KindCell k={k} /></Td>
              <Td>
                {(k.allowed_models && k.allowed_models.length > 0)
                  ? <div className="flex flex-wrap gap-1">{k.allowed_models.map((m) => <Badge key={m} variant="neutral"><span className="font-data">{m}</span></Badge>)}</div>
                  : <Badge variant="primary">no key-level limit</Badge>}
              </Td>
              <Td className="text-right font-data text-ink-soft">{k.budget_usd != null ? `$${k.budget_usd}` : "-"}</Td>
              <Td className="text-right font-data text-ink-soft">{(k.rate_limit_rpm ?? "-")} / {(k.rate_limit_tpm ?? "-")}</Td>
              <Td className="font-data text-ink-soft">{k.expires_at ? new Date(k.expires_at).toLocaleDateString() : "never"}</Td>
              <Td className="font-data text-ink-soft">
                <span data-testid={`last-used-${k.id}`}>
                  {k.last_used_at
                    ? new Date(k.last_used_at).toLocaleDateString()
                    : <span className="text-ink-faint">never used</span>}
                </span>
              </Td>
              <Td className="text-right">
                <div className="flex justify-end gap-1">
                  {k.kind === "UNCLASSIFIED" && (
                    <Button variant="ghost" size="sm" onClick={() => setClassifying(k)}>Classify</Button>
                  )}
                  <Button variant="ghost" size="sm" onClick={() => setTestKey({ allowed: k.allowed_models })}>Test</Button>
                  <Button variant="ghost" size="sm" disabled={rotate.isPending} onClick={() => rotate.mutate(k)}>Rotate</Button>
                  <Button variant="ghost" size="sm" className="text-danger hover:text-danger" onClick={() => setRevoking(k)}>Revoke</Button>
                </div>
              </Td>
            </tr>
          ))}
        </RegistryTable>
      ))}

      {classifying && (
        <ClassifyDialog keyRow={classifying} onClose={() => setClassifying(null)}
          onDone={() => { setClassifying(null); qc.invalidateQueries({ queryKey: ["keys", orgId] }); }} />
      )}

      {/* create drawer */}
      <Dialog open={creating} onOpenChange={setCreating}>
        <DialogContent>
          <DialogHeader><DialogTitle>Create a key</DialogTitle></DialogHeader>
          <KeyForm
            orgId={orgId}
            modelOptions={modelOptions}
            onIssued={(k) => { setCreating(false); qc.invalidateQueries({ queryKey: ["keys", orgId] }); setIssued(k); }}
            onCancel={() => setCreating(false)}
          />
        </DialogContent>
      </Dialog>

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

function Header({ onAdd, hideAdd }: { onAdd: () => void; hideAdd?: boolean }) {
  return (
    <div className="flex items-center justify-between">
      <div>
        <PageTitle page="keys" className="text-2xl font-semibold tracking-tight text-ink">API keys</PageTitle>
        <p className="mt-1 text-sm text-ink-soft">How your apps reach the gateway - scoped, budgeted, revocable.</p>
      </div>
      {!hideAdd && <Button onClick={onAdd}><Plus aria-hidden /> Create a key</Button>}
    </div>
  );
}

function NoOrg({ onCreated }: { onCreated: (id: string) => void }) {
  const [name, setName] = useState("");
  const create = useMutation({ mutationFn: () => orgs.create(name.trim()), onSuccess: (o) => onCreated(o.id) });
  return (
    <AuroraWash className="mt-6 flex min-h-[50vh] items-center justify-center rounded-(--radius-card) border border-hairline">
      <div className="max-w-md px-8 py-16 text-center">
        <h2 className="text-2xl font-semibold tracking-tight text-ink">Create an organization first</h2>
        <p className="mt-2 text-sm leading-relaxed text-ink-soft">Keys belong to an organization. Name yours to get started.</p>
        <form className="mt-6 flex items-center justify-center gap-2" onSubmit={(e) => { e.preventDefault(); create.mutate(); }}>
          <input className="h-10 w-56 rounded-(--radius-control) border border-hairline bg-ground px-3 text-sm text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
            value={name} onChange={(e) => setName(e.target.value)} placeholder="Acme Corp" aria-label="Organization name" />
          <Button type="submit" disabled={!name.trim() || create.isPending}>{create.isPending ? "Creating..." : "Create"}</Button>
        </form>
      </div>
    </AuroraWash>
  );
}
