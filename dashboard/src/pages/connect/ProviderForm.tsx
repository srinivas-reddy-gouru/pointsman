import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { Switch } from "@/components/ui/switch";
import { QuirksEditor, QUIRK_PRESETS } from "@/components/registry/QuirksEditor";
import { providers, type AdapterType, type Provider, type ProviderRequest, type Quirks } from "@/lib/registry";
import { ApiError } from "@/lib/api";

const ADAPTERS: { value: AdapterType; label: string; needsUrl: boolean }[] = [
  { value: "openai_compatible", label: "OpenAI-compatible", needsUrl: true },
  { value: "openai", label: "OpenAI", needsUrl: false },
  { value: "anthropic", label: "Anthropic", needsUrl: false },
  { value: "ollama", label: "Ollama (local)", needsUrl: true },
];

export interface ProviderDraft {
  name: string;
  adapter_type: AdapterType;
  base_url: string;
  credential_ref: string;
  timeout_ms: string;
  quirks: Quirks;
  enabled: boolean;
}

export function emptyDraft(): ProviderDraft {
  return { name: "", adapter_type: "openai_compatible", base_url: "", credential_ref: "",
           timeout_ms: "", quirks: {}, enabled: false };
}

export function fromProvider(p: Provider): ProviderDraft {
  return {
    name: p.name, adapter_type: p.adapter_type, base_url: p.base_url ?? "",
    credential_ref: p.credential_ref ?? "", timeout_ms: p.timeout_ms?.toString() ?? "",
    quirks: p.quirks ?? {}, enabled: p.enabled,
  };
}

export function draftToRequest(d: ProviderDraft): ProviderRequest {
  return {
    name: d.name.trim(),
    adapter_type: d.adapter_type,
    base_url: d.base_url.trim() || null,
    credential_ref: d.credential_ref.trim() || null,
    timeout_ms: d.timeout_ms ? Number(d.timeout_ms) : null,
    quirks: d.quirks,
    enabled: d.enabled,
  };
}

/**
 * The single-page provider form (working treatment) for creating/editing a
 * provider after the first. Fields → the closed adapter set, base_url only
 * where the adapter needs it, credential_ref as an env reference, and the
 * curated quirks editor (Ruling B). The first-provider case uses the wizard
 * instead (Ruling A).
 */
export function ProviderForm({
  initial,
  editingId,
  onDone,
}: {
  initial: ProviderDraft;
  editingId?: string;
  onDone: () => void;
}) {
  const qc = useQueryClient();
  const [draft, setDraft] = useState<ProviderDraft>(initial);
  const adapter = ADAPTERS.find((a) => a.value === draft.adapter_type)!;

  const save = useMutation({
    mutationFn: () =>
      editingId
        ? providers.update(editingId, draftToRequest(draft))
        : providers.create(draftToRequest(draft)),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["providers"] });
      onDone();
    },
  });

  return (
    <form
      className="space-y-5"
      onSubmit={(e) => { e.preventDefault(); save.mutate(); }}
    >
      <div className="space-y-1.5">
        <Label htmlFor="pf-name">Name</Label>
        <Input id="pf-name" value={draft.name} disabled={!!editingId}
          onChange={(e) => setDraft({ ...draft, name: e.target.value })}
          placeholder="deepseek" />
        {editingId && <p className="text-xs text-ink-faint">Name is immutable - a rename is a new provider.</p>}
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="pf-adapter">Adapter</Label>
        <Select
          value={draft.adapter_type}
          onValueChange={(v) => {
            const preset = Object.values(QUIRK_PRESETS);
            // pre-fill nothing on adapter change here; presets live in the quirks editor
            void preset;
            setDraft({ ...draft, adapter_type: v as AdapterType });
          }}
        >
          <SelectTrigger id="pf-adapter"><SelectValue /></SelectTrigger>
          <SelectContent>
            {ADAPTERS.map((a) => <SelectItem key={a.value} value={a.value}>{a.label}</SelectItem>)}
          </SelectContent>
        </Select>
      </div>

      {adapter.needsUrl && (
        <div className="space-y-1.5">
          <Label htmlFor="pf-url">Base URL</Label>
          <Input id="pf-url" className="font-data" value={draft.base_url}
            onChange={(e) => setDraft({ ...draft, base_url: e.target.value })}
            placeholder="https://api.deepseek.com" />
        </div>
      )}

      <div className="space-y-1.5">
        <Label htmlFor="pf-cred">Credential reference</Label>
        <Input id="pf-cred" className="font-data" value={draft.credential_ref}
          onChange={(e) => setDraft({ ...draft, credential_ref: e.target.value })}
          placeholder="env:DEEPSEEK_API_KEY" />
        <p className="text-xs text-ink-faint">An <span className="font-data">env:NAME</span> reference - the secret itself never touches this API or the database.</p>
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="pf-timeout">Timeout (ms)</Label>
        <Input id="pf-timeout" type="number" className="w-40 font-data" value={draft.timeout_ms}
          onChange={(e) => setDraft({ ...draft, timeout_ms: e.target.value })}
          placeholder="30000" />
      </div>

      <div>
        <Label>Vendor quirks</Label>
        <p className="mb-3 text-xs text-ink-faint">Small deviations from the OpenAI contract - leave them off unless the vendor needs them.</p>
        <QuirksEditor value={draft.quirks} onChange={(quirks) => setDraft({ ...draft, quirks })} showPresets />
      </div>

      <div className="flex items-center justify-between border-t border-hairline pt-4">
        <div className="flex items-center gap-2">
          <Switch id="pf-enabled" checked={draft.enabled}
            onCheckedChange={(on) => setDraft({ ...draft, enabled: on })} />
          <Label htmlFor="pf-enabled">Enabled</Label>
        </div>
        <div className="flex gap-2">
          <Button type="button" variant="outline" onClick={onDone} disabled={save.isPending}>Cancel</Button>
          <Button type="submit" disabled={save.isPending || !draft.name.trim()}>
            {save.isPending ? "Saving..." : editingId ? "Save changes" : "Add provider"}
          </Button>
        </div>
      </div>

      {save.error instanceof ApiError && (
        <p role="alert" className="text-sm text-danger">{save.error.message}</p>
      )}
    </form>
  );
}
