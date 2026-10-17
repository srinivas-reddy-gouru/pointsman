import {ModelIdSuggestions} from "@/components/registry/ModelIdSuggestions";
import { EditConflict } from "@/components/registry/EditConflict";
import { ModelAdvanced } from "@/components/registry/ModelAdvanced";
import { ProviderPicker } from "@/components/workspace/ProviderPicker";
import { SearchableSelect } from "@/components/workspace/SearchableSelect";
import { useMemo, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Info } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Switch } from "@/components/ui/switch";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { models, providers, changedRegistryFields, type Model } from "@/lib/registry";
import {
  type ModelDraft, validateLifecycle, draftToRequest, emptyModelDraft, fromModel,
  dailyCostEstimate,
} from "@/pages/connect/modelLifecycle";

/**
 * The model create/edit form (working treatment): provider select, id +
 * aliases, prices with a live daily-cost preview, lifecycle controls enforced
 * client-side (REQ-REG).
 *
 * <p>No routing-patterns control: resolution is deterministic (exact → alias →
 * successor → normalized → prefix; D-S3-1 "no fuzzy matching") and never reads
 * per-model regexes — an editable regex field would be a control that lies.
 * The retired field is not authored; the server leaves its historical column alone.
 */
export function ModelForm({
  initial,
  editing,
  providerNames,
  remoteProviders = false,
  onDone,
}: {
  initial: ModelDraft;
  editing?: Model;
  providerNames: string[];
  remoteProviders?: boolean;
  onDone: () => void;
}) {
  const qc = useQueryClient();
  const [revision,setRevision]=useState(editing?.revision);
  const [draft, setDraft] = useState<ModelDraft>(initial);
  const provider = useQuery({queryKey:["providers","entry",draft.provider_name],queryFn:()=>providers.entry(draft.provider_name),enabled:!!draft.provider_name});
  const [reviewed,setReviewed]=useState("");
  const impact=(d:ModelDraft)=>({capabilities:d.capabilities,family:d.family,context_window:d.context_window,max_output:d.max_output,max_input:d.max_input,context_overflow:d.context_overflow});
  const impactFingerprint=JSON.stringify(impact(draft));
  const needsReview=!!editing && impactFingerprint!==JSON.stringify(impact(initial));
  const [numericError,setNumericError]=useState("");
  const [submitted, setSubmitted] = useState(false);
  const [fallbackInfo, setFallbackInfo] = useState(false);

  const editingNonActive = !!editing && (editing.lifecycle ?? "ACTIVE") !== "ACTIVE";
  const validation = useMemo(() => validateLifecycle(draft, editingNonActive), [draft, editingNonActive]);

  const cost = dailyCostEstimate(
    draft.input_per1k ? Number(draft.input_per1k) : null,
    draft.output_per1k ? Number(draft.output_per1k) : null,
  );

  const save = useMutation({
    mutationFn: () =>
      editing
        ? models.edit(editing.id, revision, changedRegistryFields(draftToRequest(initial),draftToRequest(draft)))
        : models.create(draftToRequest(draft)),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["models"] }); onDone(); },
  });

  function submit(e: React.FormEvent) {
    e.preventDefault();
    setSubmitted(true);
    if (!validation.ok) return;   // client-side gate — never eat a raw 400
    const numbers = [draft.input_per1k,draft.output_per1k,draft.cache_read_per1k,draft.cache_write_per1k];
    if(numbers.some(v=>v.trim()!==""&&(!Number.isFinite(Number(v))||Number(v)<0))) {setNumericError("Prices must be finite and non-negative; blank is undeclared, zero is free.");return;}
    if([draft.max_input,draft.max_output,draft.context_window].some(v=>v.trim()!==""&&(!Number.isSafeInteger(Number(v))||Number(v)<1)) || (draft.max_input && draft.context_window && Number(draft.max_input)>Number(draft.context_window))) {setNumericError("Token limits must be positive integers. Maximum input cannot exceed the context window.");return;}
    if(needsReview&&reviewed!==impactFingerprint){setNumericError("Review the changed model declarations before saving.");return;}
    setNumericError("");
    save.mutate();
  }

  const showErr = (k: keyof typeof validation.errors) => submitted && validation.errors[k];

  return (
    <form className="space-y-5" onSubmit={submit}>
      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-provider">Provider</Label>
          {remoteProviders ? <ProviderPicker value={draft.provider_name} onChange={v => setDraft({ ...draft, provider_name: v })} /> :
            <SearchableSelect label="Provider" id="mf-provider" options={providerNames.map(n => ({ value: n, label: n }))}
              value={draft.provider_name} onChange={v => setDraft({ ...draft, provider_name: v })} />}
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-id">Model ID</Label>
          <Input id="mf-id" className="font-data" value={draft.model_id} disabled={!!editing}
            onChange={(e) => setDraft({ ...draft, model_id: e.target.value })} placeholder="deepseek-chat" />
        </div>
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="mf-aliases">Aliases</Label>
        <Input id="mf-aliases" className="font-data" value={draft.aliases}
          onChange={(e) => setDraft({ ...draft, aliases: e.target.value })} placeholder="deepseek, ds-chat" />
      </div>

      {/* prices + live cost preview */}
      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-in">Input $/1k tokens</Label>
          <Input id="mf-in" type="number" step="any" min="0" className="font-data" value={draft.input_per1k}
            onChange={(e) => setDraft({ ...draft, input_per1k: e.target.value })} placeholder="0.0002" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-out">Output $/1k tokens</Label>
          <Input id="mf-out" type="number" step="any" min="0" className="font-data" value={draft.output_per1k}
            onChange={(e) => setDraft({ ...draft, output_per1k: e.target.value })} placeholder="0.0006" />
        </div>
      </div>
      {(draft.input_per1k && draft.output_per1k && Number.isFinite(cost) && cost>=0) && (
        <p className="text-xs text-ink-soft">
          ≈ <span className="font-data font-medium text-ink">${cost.toFixed(2)}/day</span> at 1k requests
          <span className="text-ink-faint"> (500 in / 500 out per call)</span>
        </p>
      )}

      {(!draft.input_per1k || !draft.output_per1k) && <p className="text-xs text-ink-soft">Complete both rates for a cost scenario; blank is undeclared.</p>}
      {/* Prompt-cache rates. Blank is not "free" and not "zero" - it is UNDECLARED, and the
          gateway then prices cached tokens at the full input rate. That errs by overstating (a
          budget refuses early rather than late), but it also means a model serving 90% from cache
          prices identically to one serving none, so the router gets no cost signal to learn from.
          Both consequences are stated here, because the field's whole job is to be filled in. */}
      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-cache-read">Cache read $/1k tokens</Label>
          <Input id="mf-cache-read" type="number" step="any" min="0" className="font-data"
            value={draft.cache_read_per1k}
            onChange={(e) => setDraft({ ...draft, cache_read_per1k: e.target.value })}
            placeholder="optional" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-cache-write">Cache write $/1k tokens</Label>
          <Input id="mf-cache-write" type="number" step="any" min="0" className="font-data"
            value={draft.cache_write_per1k}
            onChange={(e) => setDraft({ ...draft, cache_write_per1k: e.target.value })}
            placeholder="optional" />
        </div>
      </div>
      {!draft.cache_read_per1k && !draft.cache_write_per1k && (
        <p data-testid="cache-rate-undeclared" className="text-xs leading-relaxed text-ink-faint">
          Left blank, cached tokens are billed at the full input rate. That overstates cost rather
          than understating it, so budgets stay safe - but the router cannot tell a model serving
          most of its tokens from cache apart from one serving none, so it loses a cost signal it
          would otherwise learn from.
        </p>
      )}

      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-ctx">Context window</Label>
          <Input id="mf-ctx" type="number" className="font-data" value={draft.context_window}
            onChange={(e) => setDraft({ ...draft, context_window: e.target.value })} placeholder="128000" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-maxout">Max output</Label>
          <Input id="mf-maxout" type="number" className="font-data" value={draft.max_output}
            onChange={(e) => setDraft({ ...draft, max_output: e.target.value })} placeholder="4096" />
        </div>
      </div>

      <div className="space-y-1.5">
        <div className="flex items-center gap-1.5">
          <Label htmlFor="mf-fallback">Fallback model</Label>
          <button type="button" aria-label="How the fallback is applied" aria-expanded={fallbackInfo}
            className="text-ink-faint hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary rounded-full"
            onClick={() => setFallbackInfo((v) => !v)}>
            <Info className="size-3.5" aria-hidden />
          </button>
        </div>
        <Input id="mf-fallback" className="font-data" value={draft.fallback_model}
          onChange={(e) => setDraft({ ...draft, fallback_model: e.target.value })} placeholder="gpt-4o-mini" />
        <ModelIdSuggestions onSelect={id=>setDraft({...draft,fallback_model:id})} />
        {fallbackInfo && (
          // the height EASES open (grid-rows expand), it doesn't snap
          <div className="grid animate-expand-in">
          <div data-testid="fallback-info" className="overflow-hidden rounded-(--radius-control) border border-hairline bg-surface/50 p-3 text-xs leading-relaxed text-ink-soft space-y-1.5">
            <p>The model to try when this one is unavailable. Three things can override it:</p>
            <ul className="list-disc space-y-1 pl-4">
              <li>The fallback is only used if it's allowed for the requesting key - a key's allow-list always wins; a fallback outside it is skipped.</li>
              <li>The fallback must support what the request needs - if the request needs a capability (say, vision) this fallback lacks, it's skipped.</li>
              <li>Fallbacks are tried after other deployments of this exact model, and before the gateway's automatic same-family and tier fallbacks.</li>
            </ul>
            <p className="text-ink-faint">Fallbacks chain: if this model's fallback has a fallback of its own, the gateway follows the links (loops are detected and stopped).</p>
          </div>
          </div>
        )}
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="mf-tags">Tags</Label>
        <Input id="mf-tags" className="font-data" value={draft.tags}
          onChange={(e) => setDraft({ ...draft, tags: e.target.value })} placeholder="chat, reasoning" />
      </div>

      {/* lifecycle */}
      <div className="rounded-(--radius-control) border border-hairline bg-surface/50 p-4 space-y-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-lifecycle">Lifecycle</Label>
          <Select value={draft.lifecycle} onValueChange={(v) => setDraft({ ...draft, lifecycle: v as ModelDraft["lifecycle"] })}>
            <SelectTrigger id="mf-lifecycle"><SelectValue /></SelectTrigger>
            <SelectContent>
              <SelectItem value="ACTIVE">Active</SelectItem>
              <SelectItem value="DEPRECATED">Deprecated</SelectItem>
              <SelectItem value="RETIRED">Retired</SelectItem>
            </SelectContent>
          </Select>
          {showErr("lifecycle") && <p role="alert" className="text-xs text-danger">{validation.errors.lifecycle}</p>}
        </div>

        {draft.lifecycle === "DEPRECATED" && (
          <div className="space-y-1.5">
            <Label htmlFor="mf-retire">Retirement date</Label>
            <Input id="mf-retire" type="date" className="w-48 font-data" value={draft.retirement_date}
              onChange={(e) => setDraft({ ...draft, retirement_date: e.target.value })} />
            {showErr("retirement_date") && <p role="alert" className="text-xs text-danger">{validation.errors.retirement_date}</p>}
          </div>
        )}

        {draft.lifecycle === "RETIRED" && (
          <div className="space-y-2">
            <div className="space-y-1.5">
              <Label htmlFor="mf-successor">Successor model</Label>
              <Input id="mf-successor" className="font-data" value={draft.successor_model}
                disabled={draft.no_successor_ack}
                onChange={(e) => setDraft({ ...draft, successor_model: e.target.value })} placeholder="deepseek-v3" />
              {!draft.no_successor_ack&&<ModelIdSuggestions onSelect={id=>setDraft({...draft,successor_model:id})} />}
            </div>
            <label className="flex items-center gap-2 text-sm text-ink-soft">
              <input type="checkbox" checked={draft.no_successor_ack}
                onChange={(e) => setDraft({ ...draft, no_successor_ack: e.target.checked })} />
              This model has no successor
            </label>
            {showErr("successor_model") && <p role="alert" className="text-xs text-danger">{validation.errors.successor_model}</p>}
          </div>
        )}
      </div>

      {provider.isError&&<p role="alert" className="text-xs text-danger">Could not verify the selected provider adapter. Existing declarations are retained. <button type="button" className="underline" onClick={()=>void provider.refetch()}>Retry provider lookup</button></p>}
      <ModelAdvanced draft={draft} change={patch=>setDraft({...draft,...patch})} reasoningAllowed={provider.data?.adapter_type==="openai_compatible"} />
      {needsReview&&<section className="border border-warn rounded-xl p-3 space-y-2"><h3 className="text-sm font-medium">Review changed model declarations</h3><p className="text-xs">Scope: this provider/model registration. Context, capability or generation changes may change eligibility or invalidate evaluated evidence.</p><details><summary>Before and proposed values</summary><pre className="max-h-52 overflow-auto whitespace-pre-wrap text-xs">{JSON.stringify({before:impact(initial),proposed:impact(draft)},null,2)}</pre></details><label className="text-sm flex gap-2"><input type="checkbox" checked={reviewed===impactFingerprint} onChange={e=>setReviewed(e.target.checked?impactFingerprint:"")}/>I reviewed these declarations</label></section>}
      {numericError && <p role="alert" className="text-xs text-danger">{numericError}</p>}
      <div className="flex items-center justify-between border-t border-hairline pt-4">
        <div className="flex items-center gap-2">
          <Switch id="mf-enabled" checked={draft.enabled}
            onCheckedChange={(on) => setDraft({ ...draft, enabled: on })} />
          <Label htmlFor="mf-enabled">Enabled</Label>
        </div>
        <div className="flex gap-2">
          <Button type="button" variant="outline" onClick={onDone} disabled={save.isPending}>Cancel</Button>
          <Button type="submit" disabled={save.isPending || !draft.provider_name || !draft.model_id.trim()}>
            {save.isPending ? "Saving..." : editing ? "Save changes" : "Add model"}
          </Button>
        </div>
      </div>

      {editing && <EditConflict error={save.error} load={()=>models.entry(editing.id)} onReviewed={r=>{setRevision(r);save.reset();}} />}
      {save.error instanceof Error && <p role="alert" className="text-sm text-danger">{save.error.message}</p>}
    </form>
  );
}

export { emptyModelDraft, fromModel };
