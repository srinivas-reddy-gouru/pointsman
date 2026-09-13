import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Switch } from "@/components/ui/switch";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { CredentialChip, ProbeChip } from "@/components/registry/StatusChip";
import { ConfirmDialog } from "@/components/registry/ConfirmDialog";
import { ProviderForm, emptyDraft, fromProvider } from "@/pages/connect/ProviderForm";
import { ProviderWizard } from "@/pages/connect/ProviderWizard";
import { providers, models, type Provider } from "@/lib/registry";

/**
 * Connect → Providers (ADMIN-only, D1). Working table with the credential and
 * probe chips + a live Test button; the FIRST provider gets the wizard moment
 * (Ruling A); an empty state invites the wizard.
 */
export default function Providers() {
  const qc = useQueryClient();
  const list = useQuery({ queryKey: ["providers"], queryFn: providers.list });
  const modelList = useQuery({ queryKey: ["models"], queryFn: models.list });

  const [mode, setMode] = useState<"list" | "wizard">("list");
  const [editing, setEditing] = useState<Provider | null>(null);
  const [creating, setCreating] = useState(false);
  const [deleting, setDeleting] = useState<Provider | null>(null);

  const toggle = useMutation({
    mutationFn: (p: Provider) => providers.update(p.id, {
      name: p.name, adapter_type: p.adapter_type, base_url: p.base_url,
      credential_ref: p.credential_ref, quirks: p.quirks ?? {}, timeout_ms: p.timeout_ms,
      enabled: !p.enabled,
    }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["providers"] }),
  });

  const probe = useMutation({
    mutationFn: (p: Provider) => providers.probe(p.id),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["providers"] }),
  });

  const del = useMutation({
    mutationFn: (p: Provider) => providers.remove(p.id),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["providers"] }); setDeleting(null); },
  });

  if (list.isLoading) return <QueryLoading label="Loading providers..." />;
  if (list.isError) return <div><h1 className="text-2xl font-semibold">Providers</h1>
    <QueryProblem title="Could not load providers" onRetry={() => void list.refetch()} /></div>;

  const rows = list.data ?? [];

  // Empty state → the wizard moment.
  if (mode === "wizard" || (rows.length === 0 && mode === "list")) {
    if (rows.length === 0 && mode === "list") {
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

  const modelCount = (providerName: string) =>
    (modelList.data ?? []).filter((m) => m.provider_name === providerName).length;

  return (
    <div>
      <PageHeader onAdd={() => setCreating(true)} addLabel="Add provider" />

      <RegistryTable className="mt-6" head={
        <>
          <Th>Name</Th><Th>Adapter</Th><Th>Credential</Th><Th>Probe</Th>
          <Th className="text-center">Enabled</Th><Th />
        </>
      }>
        {rows.map((p) => (
          <tr key={p.id} className="hover:bg-surface/50">
            <Td>
              <button className="font-medium text-ink hover:text-primary-deep" onClick={() => setEditing(p)}>
                {p.name}
              </button>
              {p.base_url && <div className="font-data text-xs text-ink-faint">{p.base_url}</div>}
            </Td>
            <Td><span className="font-data text-xs text-ink-soft">{p.adapter_type}</span></Td>
            <Td><CredentialChip resolves={p.credential_resolves} credentialRef={p.credential_ref} /></Td>
            <Td>
              <div className="flex items-center gap-2">
                <ProbeChip status={p.probe_status} probedAt={p.probe_at} />
                <Button variant="ghost" size="sm" disabled={probe.isPending && probe.variables?.id === p.id}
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
      </RegistryTable>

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
          deleting && modelCount(deleting.name) > 0 ? (
            <>
              <span className="font-medium text-warn">{modelCount(deleting.name)} model{modelCount(deleting.name) === 1 ? "" : "s"}</span>
              {" "}reference this provider and will stop resolving. This can't be undone.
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
    <div className="flex items-center justify-between">
      <div>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Providers</h1>
        <p className="mt-1 text-sm text-ink-soft">The upstreams the gateway routes to.</p>
      </div>
      {!hideAdd && <Button onClick={onAdd}><Plus aria-hidden /> {addLabel}</Button>}
    </div>
  );
}
