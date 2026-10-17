import { EditConflict } from "@/components/registry/EditConflict";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { Switch } from "@/components/ui/switch";
import { QuirksEditor, QUIRK_PRESETS } from "@/components/registry/QuirksEditor";
import { providers, changedRegistryFields, type AdapterType, type Provider, type ProviderRequest, type Quirks } from "@/lib/registry";

const ADAPTERS: { value: AdapterType; label: string; needsUrl: boolean }[] = [
  { value: "openai_compatible", label: "OpenAI-compatible", needsUrl: true },
  { value: "openai", label: "OpenAI", needsUrl: false },
  { value: "anthropic", label: "Anthropic", needsUrl: false },
  { value: "ollama", label: "Ollama (local)", needsUrl: true },
];

export interface ProviderDraft {
  revision?: string;
  extra_headers: Record<string, unknown>;
  name: string;
  adapter_type: AdapterType;
  base_url: string;
  credential_ref: string;
  timeout_ms: string;
  quirks: Quirks;
  enabled: boolean;
}

export function emptyDraft(): ProviderDraft {
  return { extra_headers: {}, name: "", adapter_type: "openai_compatible", base_url: "", credential_ref: "",
           timeout_ms: "", quirks: {}, enabled: false };
}

export function fromProvider(p: Provider): ProviderDraft {
  return {
    revision: p.revision, extra_headers: p.extra_headers ?? {},
    name: p.name, adapter_type: p.adapter_type, base_url: p.base_url ?? "",
    credential_ref: p.credential_ref ?? "", timeout_ms: p.timeout_ms?.toString() ?? "",
    quirks: p.quirks ?? {}, enabled: p.enabled,
  };
}

export function draftToRequest(d: ProviderDraft): ProviderRequest {
  return {
    extra_headers: d.extra_headers,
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
  const [revision,setRevision]=useState(initial.revision);
  const [headers,setHeaders]=useState(JSON.stringify(initial.extra_headers,null,2));
  const [reviewed,setReviewed]=useState("");
  const impactFingerprint=JSON.stringify([draft.base_url,draft.credential_ref,headers]);
  const needsReview=!!editingId&&(draft.base_url!==initial.base_url||draft.credential_ref!==initial.credential_ref||headers!==JSON.stringify(initial.extra_headers,null,2));
  const [formError,setFormError]=useState("");
  const adapter = ADAPTERS.find((a) => a.value === draft.adapter_type)!;

  const save = useMutation({
    mutationFn: (headers: Record<string,unknown>) =>
      editingId
        ? providers.edit(editingId, revision, changedRegistryFields(draftToRequest(initial),draftToRequest({...draft,extra_headers:headers})))
        : providers.create(draftToRequest({...draft,extra_headers:headers})),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["providers"] });
      onDone();
    },
  });

  return (
    <form
      className="space-y-5"
      onSubmit={(e) => { e.preventDefault();
        try {const parsed=JSON.parse(headers);if(!parsed||Array.isArray(parsed)||typeof parsed!=="object"||(headers!==JSON.stringify(initial.extra_headers,null,2)&&Object.values(parsed).some(v=>typeof v!=="string")))throw new Error("Headers must be a JSON object of non-secret string values.");
          if(draft.timeout_ms && (!Number.isSafeInteger(Number(draft.timeout_ms)) || Number(draft.timeout_ms)<1))throw new Error("Timeout must be a positive integer in milliseconds.");
          if(needsReview&&reviewed!==impactFingerprint)throw new Error("Review the endpoint, credential reference and header changes before saving.");
          setFormError("");save.mutate(parsed);
        }catch(error){setFormError((error as Error).message);}
      }}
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
          disabled={!!editingId}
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

      {draft.adapter_type !== "openai_compatible" && <p className="text-sm text-ink-soft">This built-in adapter uses deployment-owned Spring AI clients. Configure endpoint, credentials, timeout and headers at deployment; stored row values are preserved. Only enabled changes routing availability here.</p>}
      <fieldset disabled={draft.adapter_type !== "openai_compatible"} className="space-y-4 disabled:opacity-60">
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

      </fieldset>
      {draft.adapter_type === "openai_compatible" && <details><summary className="cursor-pointer font-medium">Advanced non-secret headers</summary><p className="text-xs my-2">String map. Remove an entry deliberately to delete it. Authorization, credential-shaped and reserved headers and redaction placeholders are refused by the server. Never enter a secret.</p><textarea aria-label="Non-secret extra headers" className="studio-select w-full min-h-28 font-data text-xs" value={headers} onChange={e=>setHeaders(e.target.value)} /><p className="text-xs mt-2">Sibling credential pools remain API-only: the existing read API returns the complete pool and has no bounded page or exact-member read. Use the documented credential-pool procedure for label, reference, enabled, TPM ceiling and explicit rotation.</p></details>}
      {needsReview&&<section className="border border-warn rounded-xl p-3 space-y-2"><h3 className="font-medium text-sm">Review provider client changes</h3><p className="text-xs">Scope: this provider, shared by every routing tenant. Review the endpoint and credential reference in the fields above and all header changes in Advanced. Saving rebuilds affected clients after commit. No probe is automatic.</p><label className="flex gap-2 text-sm"><input type="checkbox" checked={reviewed===impactFingerprint} onChange={e=>setReviewed(e.target.checked?impactFingerprint:"")}/>I reviewed these client settings</label></section>}
      {formError&&<p role="alert" className="text-danger text-sm">{formError}</p>}
      {editingId&&<EditConflict allowHeaderInspection error={save.error} load={()=>providers.entry(initial.name)} onReviewed={r=>{setRevision(r);save.reset();}} />}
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

      {save.error instanceof Error && (
        <p role="alert" className="text-sm text-danger">{save.error.message}</p>
      )}
    </form>
  );
}
