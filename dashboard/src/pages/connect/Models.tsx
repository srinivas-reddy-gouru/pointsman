import { useRegistryPage } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { InventorySummary } from "@/components/workspace/InventorySummary";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Switch } from "@/components/ui/switch";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { LifecycleBadge } from "@/components/registry/StatusChip";
import { NarrowingDisclosure } from "@/components/registry/NarrowingChip";
import { ConfirmDialog } from "@/components/registry/ConfirmDialog";
import { ModelForm, emptyModelDraft, fromModel } from "@/pages/connect/ModelForm";
import { draftToRequest, fromModel as draftFromModel } from "@/pages/connect/modelLifecycle";
import { models, providers, type Model } from "@/lib/registry";

/**
 * Connect → Models (ADMIN-only, D1). Table grouped by provider; prices in
 * Geist Mono; lifecycle badge; enabled toggle. Create/edit uses ModelForm
 * (client-side REQ-REG enforcement). Empty state routes to "add a provider
 * first" when there are none.
 */
export default function Models() {
  const qc = useQueryClient();
  const collection = useRegistryPage("models", models.page);
  const modelList = collection.query;
  const providerList = useQuery({ queryKey: ["providers", "first"], queryFn: () => providers.page(0, 1) });

  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<Model | null>(null);
  const [deleting, setDeleting] = useState<Model | null>(null);



  const toggle = useMutation({
    mutationFn: (m: Model) => {
      const draft = { ...draftFromModel(m), enabled: !m.enabled };
      return models.update(m.id, draftToRequest(draft));
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ["models"] }),
  });

  const del = useMutation({
    mutationFn: (m: Model) => models.remove(m.id),
    onSuccess: () => { collection.setPage(0); qc.invalidateQueries({ queryKey: ["models"] }); setDeleting(null); },
  });

  if (modelList.isError) return <><CollectionBrowser collection={collection} label="models" /><QueryProblem title="Could not load models" onRetry={() => void modelList.refetch()} /></>;
  if (providerList.isError) return <QueryProblem title="Could not load providers" onRetry={() => void providerList.refetch()} />;
  if ((modelList.isLoading && !collection.search && collection.page === 0) || providerList.isLoading) return <QueryLoading label="Loading models..." />;

  const rows = collection.visible;
  const providerNames = (providerList.data?.items ?? []).map((p) => p.name);
  const noProviders = providerNames.length === 0;

  // Grouped by provider_name.
  const grouped = collection.visible.reduce<Record<string, Model[]>>((acc, m) => {
    (acc[m.provider_name] ??= []).push(m);
    return acc;
  }, {});

  if (!collection.pending && collection.count === 0 && !collection.search && !modelList.isLoading && collection.page === 0) {
    return (
      <div>
        <Header onAdd={() => setCreating(true)} disabled={noProviders} />
        <AuroraWash className="mt-6 flex min-h-[50vh] items-center justify-center rounded-(--radius-card) border border-hairline">
          <div className="max-w-md px-8 py-16 text-center">
            <h2 className="text-2xl font-semibold tracking-tight text-ink">
              {noProviders ? "Add a provider first" : "No models yet"}
            </h2>
            <p className="mt-2 text-sm leading-relaxed text-ink-soft">
              {noProviders
                ? "Models hang off a provider. Connect a provider, then register the models it serves."
                : "Register the models your providers serve - with prices, routing patterns, and lifecycle."}
            </p>
            {!noProviders && (
              <Button className="mt-6" onClick={() => setCreating(true)}><Plus aria-hidden /> Add a model</Button>
            )}
          </div>
        </AuroraWash>
        {renderCreateDialog()}
      </div>
    );
  }

  return (
    <div>
      <Header onAdd={() => setCreating(true)} disabled={noProviders} />

      <InventorySummary items={[
        { label: "Matching models", value: collection.count, note: "Models matching this search" },
        { label: "Enabled on this page", value: rows.filter(m => m.enabled).length, note: "Access and lifecycle rules still apply" },
        { label: "Providers on this page", value: new Set(rows.map(m => m.provider_name)).size, note: "Providers represented on this page" },
      ]} />
      <CollectionBrowser collection={collection} label="models" placeholder="Search model ID, provider or family" />
      {modelList.isFetching && <p role="status">Loading models...</p>}
      <div className="mt-6 space-y-8">
        {Object.entries(grouped).map(([providerName, group]) => (
          <div key={providerName}>
            <h2 className="mb-2 flex items-center gap-2 text-sm font-medium text-ink">
              {providerName}
              <span className="text-xs font-normal text-ink-faint">{group.length} model{group.length === 1 ? "" : "s"}</span>
            </h2>
            <RegistryTable head={
              <>
                <Th>Model</Th><Th className="text-right">Input $/1k</Th><Th className="text-right">Output $/1k</Th>
                <Th className="text-right">Cache $/1k</Th>
                <Th className="text-right">Context</Th><Th>Lifecycle</Th><Th className="text-center">Enabled</Th><Th />
              </>
            }>
              {group.map((m) => (
                <tr key={m.id} className="hover:bg-surface/50">
                  <Td>
                    <button className="font-data font-medium text-ink hover:text-primary-deep" onClick={() => setEditing(m)}>
                      {m.model_id}
                    </button>
                    {(m.aliases ?? []).length > 0 && (
                      <div className="font-data text-xs text-ink-faint">{(m.aliases ?? []).join(", ")}</div>
                    )}
                    {/* N-2b: the successor edge + the derived narrowing annotation. SILENCE when the
                        successor fully covers — the bare arrow IS the all-clear (no cry-wolf). */}
                    {m.successor_model && (
                      <div className="mt-1 flex flex-wrap items-center gap-2 text-[12px] text-ink-soft">
                        <span className="inline-flex items-center gap-1">
                          <span aria-hidden>-&gt;</span>
                          <span className="font-data text-primary-deep">{m.successor_model}</span>
                        </span>
                        <NarrowingDisclosure warnings={m.warnings ?? []} successor={m.successor_model} />
                      </div>
                    )}
                  </Td>
                  <Td className="text-right font-data text-ink-soft">{m.input_per1k != null ? `$${m.input_per1k}` : "-"}</Td>
                  <Td className="text-right font-data text-ink-soft">{m.output_per1k != null ? `$${m.output_per1k}` : "-"}</Td>
                  <CacheRateCell model={m} />
                  <Td className="text-right font-data text-ink-soft">{m.context_window?.toLocaleString() ?? "-"}</Td>
                  <Td><LifecycleBadge lifecycle={m.lifecycle} /></Td>
                  <Td className="text-center">
                    <Switch checked={m.enabled} aria-label={`${m.model_id} enabled`} onCheckedChange={() => toggle.mutate(m)} />
                  </Td>
                  <Td className="text-right">
                    <Button variant="ghost" size="sm" className="text-danger hover:text-danger" onClick={() => setDeleting(m)}>Delete</Button>
                  </Td>
                </tr>
              ))}
            </RegistryTable>
          </div>
        ))}
      </div>

      {renderCreateDialog()}

      <Dialog open={!!editing} onOpenChange={(o) => { if (!o) setEditing(null); }}>
        <DialogContent>
          <DialogHeader><DialogTitle>Edit {editing?.model_id}</DialogTitle></DialogHeader>
          {editing && (
            <ModelForm initial={fromModel(editing)} editing={editing} providerNames={providerNames} remoteProviders
              onDone={() => setEditing(null)} />
          )}
        </DialogContent>
      </Dialog>

      <ConfirmDialog
        open={!!deleting}
        onOpenChange={(o) => { if (!o) setDeleting(null); }}
        title={`Delete ${deleting?.model_id}?`}
        description="This removes the model from the registry. This can't be undone."
        confirmLabel="Delete model"
        busy={del.isPending}
        onConfirm={() => deleting && del.mutate(deleting)}
      />
    </div>
  );

  function renderCreateDialog() {
    return (
      <Dialog open={creating} onOpenChange={setCreating}>
        <DialogContent>
          <DialogHeader><DialogTitle>Add model</DialogTitle></DialogHeader>
          <ModelForm initial={emptyModelDraft(providerNames[0] ?? "")} providerNames={providerNames} remoteProviders
            onDone={() => setCreating(false)} />
        </DialogContent>
      </Dialog>
    );
  }
}

/**
 * The declared prompt-cache rates, read / write.
 *
 * <p>"undeclared" is spelled out rather than shown as a dash, because a dash beside two dollar
 * figures reads as zero, and zero is the one thing this is not: with no rate declared the gateway
 * bills cached tokens at the FULL INPUT RATE. An operator scanning this column is looking for the
 * rows quietly overstating their cost, and a dash hides exactly those.
 */
function CacheRateCell({ model }: { model: Model }) {
  const read = model.cache_read_per1k;
  const write = model.cache_write_per1k;
  if (read == null && write == null) {
    return (
      <Td className="text-right">
        <span className="text-[11.5px] text-ink-faint"
          title="No cache rates declared: cached tokens bill at the full input rate, which overstates cost and leaves the router without a cache cost signal.">
          undeclared
        </span>
      </Td>
    );
  }
  return (
    <Td className="text-right font-data text-ink-soft">
      <span title="read / write per 1k tokens">
        {read != null ? `$${read}` : "-"}<span className="text-ink-faint"> / </span>{write != null ? `$${write}` : "-"}
      </span>
    </Td>
  );
}

function Header({ onAdd, disabled }: { onAdd: () => void; disabled: boolean }) {
  return (
    <div className="flex items-center justify-between">
      <div>
        <PageTitle page="models" className="text-2xl font-semibold tracking-tight text-ink">Models</PageTitle>
        <p className="mt-1 text-sm text-ink-soft">The models your providers serve.</p>
      </div>
      <Button onClick={onAdd} disabled={disabled}><Plus aria-hidden /> Add model</Button>
    </div>
  );
}
