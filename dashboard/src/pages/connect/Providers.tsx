import { useRegistryPage } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { EntityMark, InventorySummary } from "@/components/workspace/InventorySummary";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { LayoutGrid, List, Plus } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Switch } from "@/components/ui/switch";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { CredentialChip, ProbeChip } from "@/components/registry/StatusChip";
import { ConfirmDialog } from "@/components/registry/ConfirmDialog";
import { ProviderForm, emptyDraft, fromProvider } from "@/pages/connect/ProviderForm";
import { ProviderWizard } from "@/pages/connect/ProviderWizard";
import { providers, type Provider } from "@/lib/registry";

/**
 * Connect → Providers (ADMIN-only, D1). Working table with the credential and
 * probe chips + a live Test button; the FIRST provider gets the wizard moment
 * (Ruling A); an empty state invites the wizard.
 */
export default function Providers() {
  const qc = useQueryClient();
  const collection = useRegistryPage("providers", providers.page);
  const list = collection.query;

  const [chosenView, setView] = useState<"cards" | "table" | null>(null);
  const [mode, setMode] = useState<"list" | "wizard">("list");
  const [editing, setEditing] = useState<Provider | null>(null);
  const [creating, setCreating] = useState(false);
  const [deleting, setDeleting] = useState<Provider | null>(null);



  const toggle = useMutation({
    mutationFn: (p: Provider) => providers.edit(p.id, p.revision, { enabled: !p.enabled }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["providers"] }),
  });

  const probe = useMutation({
    mutationFn: (p: Provider) => providers.probe(p.id),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["providers"] }),
  });

  const del = useMutation({
    mutationFn: (p: Provider) => providers.remove(p.id),
    onSuccess: () => { collection.setPage(0); qc.invalidateQueries({ queryKey: ["providers"] }); setDeleting(null); },
  });

  if (list.isLoading && !collection.search && collection.page === 0) return <QueryLoading label="Loading providers..." />;
  if (list.isError) return <div><PageTitle page="providers" className="text-2xl font-semibold">Providers</PageTitle>
    <CollectionBrowser collection={collection} label="providers" /><QueryProblem title="Could not load providers" onRetry={() => void list.refetch()} /></div>;

  const rows = collection.visible;
  const view = chosenView ?? (collection.count > 25 ? "table" : "cards");
  if (chosenView === null && list.data) setView(view);

  // Empty state → the wizard moment.
  if (mode === "wizard" || (!collection.pending && collection.count === 0 && !collection.search && !list.isLoading && collection.page === 0 && mode === "list")) {
    if (!collection.pending && collection.count === 0 && !collection.search && !list.isLoading && collection.page === 0 && mode === "list") {
      return (
        <div>
          <PageHeader onAdd={() => setMode("wizard")} addLabel="Add your first provider" />
          <AuroraWash className="mt-6 flex min-h-[50vh] items-center justify-center rounded-(--radius-card) border border-hairline">
            <div className="max-w-md px-8 py-16 text-center">
              <h2 className="text-2xl font-semibold tracking-tight text-ink">No providers yet</h2>
              <p className="mt-2 text-sm leading-relaxed text-ink-soft">
                A provider is an upstream the gateway routes to - OpenAI, Anthropic, or any
                OpenAI-compatible endpoint. Connect one to start routing.
              </p>
              <Button className="mt-6" onClick={() => setMode("wizard")}>
                <Plus aria-hidden /> Connect a provider
              </Button>
            </div>
          </AuroraWash>
        </div>
      );
    }
    return (
      <div>
        <PageHeader onAdd={() => {}} hideAdd />
        <div className="mt-6"><ProviderWizard onExit={() => setMode("list")} /></div>
      </div>
    );
  }

  const deletingCount = deleting ? list.data?.modelCounts?.[deleting.name] : undefined;
  const modelCount = (providerName: string) =>
    list.data?.modelCounts?.[providerName] ?? "Unavailable";

  return (
    <div>
      <PageHeader onAdd={() => setCreating(true)} addLabel="Add provider" />

      <InventorySummary items={[
        { label: "Matching providers", value: collection.count, note: "Providers matching this search" },
        { label: "Enabled on this page", value: rows.filter(p => p.enabled).length, note: "Configured state, not a health verdict" },
        { label: "Probed on this page", value: rows.filter(p => p.probe_status != null).length, note: "Inspect the recorded result below" },
      ]} />
      <div className="collection-toolbar mt-6 flex flex-wrap items-center justify-between gap-3">
        <div><h2 className="text-sm font-semibold">Provider library</h2><p className="mt-1 text-xs text-ink-faint">Endpoints, credentials and connection checks</p></div>
        <div className="view-switch" aria-label="Provider layout">
          <Button variant="ghost" size="sm" aria-pressed={view === "cards"} onClick={() => setView("cards")}><LayoutGrid aria-hidden />Cards</Button>
          <Button variant="ghost" size="sm" aria-pressed={view === "table"} onClick={() => setView("table")}><List aria-hidden />Table</Button>
        </div>
      </div>
      <CollectionBrowser collection={collection} label="providers" placeholder="Search provider, adapter or endpoint" />
      {list.isFetching && <p role="status">Loading providers...</p>}
      {view === "cards" ? (
        <div className="provider-grid mt-4">
          {collection.visible.map(p => (
            <article className="provider-card" key={p.id}>
              <div className="flex items-start justify-between gap-3">
                <EntityMark name={p.name} />
                <Switch checked={p.enabled} aria-label={`${p.name} enabled`}
                  disabled={toggle.isPending} onCheckedChange={() => toggle.mutate(p)} />
              </div>
              <button className="provider-name mt-5 text-left text-lg font-semibold tracking-tight hover:text-primary-deep"
                onClick={() => setEditing(p)}>{p.name}</button>
              <p className="mt-1 break-all font-data text-[11px] text-ink-faint">
                {p.base_url ?? "Adapter-managed endpoint"}
              </p>
              <div className="provider-facts">
                <div><span>Adapter</span><strong>{p.adapter_type}</strong></div>
                <div><span>Registered models</span>
                  <strong>{!list.data ? "Unavailable" : modelCount(p.name)}</strong>
                </div>
              </div>
              <div className="provider-status flex flex-wrap gap-2">
                {p.adapter_type === "openai_compatible" ? <CredentialChip resolves={p.credential_resolves} credentialRef={p.credential_ref} /> : <span className="text-xs text-ink-soft">Deployment-owned credential</span>}
                {p.adapter_type === "openai_compatible" ? <ProbeChip status={p.probe_status} probedAt={p.probe_at} /> : <span className="text-xs text-ink-soft">Deployment health</span>}
              </div>
              <div className="provider-actions">
                <Button variant="outline" size="sm"
                  disabled={p.adapter_type !== "openai_compatible" || (probe.isPending && probe.variables?.id === p.id)} onClick={() => probe.mutate(p)}>
                  {probe.isPending && probe.variables?.id === p.id ? "Testing..." : "Test"}
                </Button>
                <Button variant="ghost" size="sm" aria-label={`Configure ${p.name}`}
                  onClick={() => setEditing(p)}>Configure</Button>
                {p.adapter_type === "openai_compatible" ? (
                  <Button variant="ghost" size="sm" className="ml-auto text-danger"
                    onClick={() => setDeleting(p)}>Delete</Button>
                ) : (
                  <span className="ml-auto text-[11px] text-ink-faint"
                    title="Code-backed provider - disable it instead of deleting">built-in</span>
                )}
              </div>
            </article>
          ))}
        </div>
      ) : <RegistryTable className="mt-4" head={
        <>
          <Th>Name</Th><Th>Adapter</Th><Th>Credential</Th><Th>Probe</Th>
          <Th className="text-center">Enabled</Th><Th />
        </>
      }>
        {collection.visible.map((p) => (
          <tr key={p.id} className="hover:bg-surface/50">
            <Td>
              <button className="font-medium text-ink hover:text-primary-deep" onClick={() => setEditing(p)}>
                {p.name}
              </button>
              {p.base_url && <div className="font-data text-xs text-ink-faint">{p.base_url}</div>}
            </Td>
            <Td><span className="font-data text-xs text-ink-soft">{p.adapter_type}</span></Td>
            <Td>{p.adapter_type === "openai_compatible" ? <CredentialChip resolves={p.credential_resolves} credentialRef={p.credential_ref} /> : <span className="text-xs text-ink-soft">Deployment-owned credential</span>}</Td>
            <Td>
              <div className="flex items-center gap-2">
                {p.adapter_type === "openai_compatible" ? <ProbeChip status={p.probe_status} probedAt={p.probe_at} /> : <span className="text-xs text-ink-soft">Deployment health</span>}
                <Button variant="ghost" size="sm" disabled={p.adapter_type !== "openai_compatible" || (probe.isPending && probe.variables?.id === p.id)}
                  onClick={() => probe.mutate(p)}>
                  {probe.isPending && probe.variables?.id === p.id ? "Testing..." : "Test"}
                </Button>
              </div>
            </Td>
            <Td className="text-center">
              <Switch checked={p.enabled} aria-label={`${p.name} enabled`}
                onCheckedChange={() => toggle.mutate(p)} />
            </Td>
            <Td className="text-right">
              {/* Code-backed adapters (openai/anthropic/ollama) are structural —
                  the server refuses to delete them (409, "disable instead").
                  Only openai_compatible providers are deletable. */}
              {p.adapter_type === "openai_compatible" ? (
                <Button variant="ghost" size="sm" className="text-danger hover:text-danger"
                  onClick={() => setDeleting(p)}>Delete</Button>
              ) : (
                <span className="text-xs text-ink-faint" title="Code-backed provider - disable it instead of deleting">
                  built-in
                </span>
              )}
            </Td>
          </tr>
        ))}
      </RegistryTable>}

      {/* create / edit dialog (working form) */}
      <Dialog open={creating || !!editing} onOpenChange={(o) => { if (!o) { setCreating(false); setEditing(null); } }}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{editing ? `Edit ${editing.name}` : "Add provider"}</DialogTitle>
          </DialogHeader>
          <ProviderForm
            initial={editing ? fromProvider(editing) : emptyDraft()}
            editingId={editing?.id}
            onDone={() => { setCreating(false); setEditing(null); }}
          />
        </DialogContent>
      </Dialog>

      {/* delete confirm with the reference warning */}
      <ConfirmDialog
        open={!!deleting}
        onOpenChange={(o) => { if (!o) setDeleting(null); }}
        title={`Delete ${deleting?.name}?`}
        description={
          deletingCount === undefined ? "Model reference count unavailable. The gateway checks references before deletion." : deletingCount > 0 ? (
            <>
              <span className="font-medium text-warn">{deletingCount} model{deletingCount === 1 ? "" : "s"}</span>
              {" "}reference this provider. Delete or repoint them before deleting the provider.
            </>
          ) : "This can't be undone."
        }
        confirmLabel="Delete provider"
        busy={del.isPending}
        onConfirm={() => deleting && del.mutate(deleting)}
      />
    </div>
  );
}

function PageHeader({ onAdd, addLabel, hideAdd }: { onAdd: () => void; addLabel?: string; hideAdd?: boolean }) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-4">
      <div>
        <PageTitle page="providers" className="text-2xl font-semibold tracking-tight text-ink">Providers</PageTitle>
        <p className="mt-1 text-sm text-ink-soft">The upstreams the gateway routes to.</p>
      </div>
      {!hideAdd && <Button onClick={onAdd}><Plus aria-hidden /> {addLabel}</Button>}
    </div>
  );
}
