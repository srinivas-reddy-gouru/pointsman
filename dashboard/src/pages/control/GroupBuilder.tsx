import { SearchableSelect } from "@/components/workspace/SearchableSelect";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useEffect, useState } from "react";
import { useServerCollection } from "@/lib/useRegistryPage";
import { useDebouncedValue } from "@/lib/useDebouncedValue";
import { useQuery } from "@tanstack/react-query";
import { Download, Plus } from "lucide-react";
import { models as modelApi, groupDrafts } from "@/lib/registry";
import { type ConfigEntry } from "@/lib/control";
import { type GroupDraft, exportGroupDraft, groupDraftErrors } from "@/lib/groupDraft";
import { parseGroups } from "@/pages/control/routeSim";
import { STRATEGY_CATALOG } from "@/pages/control/strategyCatalog";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";
import { Link } from "react-router-dom";

const blank = (): GroupDraft => ({ name: "", strategy: "priority", description: "", when: "", downgradeTo: "", learnedWeights: false, sessionAffinity: false, candidates: [] });
export default function GroupBuilder({ entries }: { entries: ConfigEntry[] }) {
  const members = useServerCollection(["group-registry"], (page, size, search) => modelApi.page(page, size, search, true));
  const modelsQ = members.query;
  const [draft, setDraft] = useState<GroupDraft>(blank);
  const [review, setReview] = useState(false);
  const [restoreError,setRestoreError] = useState("");
  const groups = parseGroups(entries);
  const names = groups.map(g => g.name);
  const ids = draft.candidates.map(c => c.modelId);
  const refsQ = useQuery({ queryKey: ["group-references", ids], queryFn: () => groupDrafts.references(ids), enabled: ids.length > 0 });
  const models = [...new Map([...members.visible, ...(refsQ.data ?? [])].map(m => [m.id, m])).values()];
  const checkedDraft = useDebouncedValue(draft);
  const validationQ = useQuery({ queryKey: ["group-validation", checkedDraft], queryFn: () => groupDrafts.validate(checkedDraft),
    enabled: !!draft.name && ids.length > 0, retry: false });
  const verified = modelsQ.isSuccess && !modelsQ.isError && (ids.length === 0 || refsQ.isSuccess && !refsQ.isError)
    && validationQ.isSuccess && !validationQ.isError && checkedDraft === draft;
  const errors = [...new Set([...groupDraftErrors(draft, models, names), ...(validationQ.data?.errors ?? [])])];
  const yaml = verified && errors.length === 0 ? exportGroupDraft(draft, models, names) : "";
  const dirty = JSON.stringify(draft) !== JSON.stringify(blank());
  useEffect(() => {
    if (!dirty) return;
    const warn = (e: BeforeUnloadEvent) => { e.preventDefault(); e.returnValue = ""; };
    window.addEventListener("beforeunload", warn); return () => window.removeEventListener("beforeunload", warn);
  }, [dirty]);
  const chosen = useCollection(draft.candidates, c => { const m = models.find(m => m.id === c.modelId); return `${m?.model_id ?? c.modelId} ${m?.provider_name ?? ""}`; });
  const change = (patch: Partial<GroupDraft>) => { setDraft(d => ({ ...d, ...patch })); setReview(false); };
  return <div className="space-y-5">
    <section className="collection-toolbar"><h2 className="font-semibold">Create a routing group</h2><p className="mt-2 max-w-3xl text-sm leading-6 text-ink-soft">Give a set of models one request name. Build a local draft, review the YAML, then merge and deploy it. Groups require a gateway restart; this form does not save or activate them.</p><p className="mt-2 text-xs text-ink-faint">Drafts stay local. Download the editable draft to restore it later, or export validated YAML for deployment.</p></section>
    <div className="collection-toolbar flex flex-wrap items-center gap-3">
      <label className="text-xs">Restore a local draft<input className="ml-2 max-w-full text-xs" type="file" accept="application/json,.json" aria-label="Restore a local draft" onChange={async e => {
        setRestoreError("");
        try {
          const file=e.target.files?.[0]; if(!file) return; if(file.size>1000000) throw new Error("Draft exceeds 1 MB.");
          const saved=JSON.parse(await file.text()); const d=saved.draft;
          if(saved.schema!=="pointsman-group-draft/v1" || !d || !["name","strategy","description","when","downgradeTo"].every(k=>typeof d[k]==="string")
            || typeof d.learnedWeights!=="boolean" || typeof d.sessionAffinity!=="boolean" || !Array.isArray(d.candidates) || d.candidates.length>1000
            || d.candidates.some((c: {modelId?:unknown;weight?:unknown})=>!c || typeof c.modelId!=="string" || typeof c.weight!=="string")) throw new Error("Unsupported or invalid local group draft.");
          setDraft(d);setReview(false);
        } catch(error) {setRestoreError(error instanceof Error?error.message:"Could not restore this draft");}
        e.target.value="";
      }} /></label>
      <Button size="sm" variant="outline" disabled={!dirty} onClick={()=>{const url=URL.createObjectURL(new Blob([JSON.stringify({schema:"pointsman-group-draft/v1",draft},null,2)],{type:"application/json"}));const a=document.createElement("a");a.href=url;a.download=`${draft.name||"routing-group"}-draft.json`;a.click();URL.revokeObjectURL(url);}}>Download editable local draft</Button>
      {restoreError && <p role="alert" className="text-xs text-danger">{restoreError}</p>}
    </div>
    {modelsQ.isLoading || refsQ.isLoading ? <QueryLoading label="Reading the model registry..." /> : null}
    {(modelsQ.isError || refsQ.isError || validationQ.isError) && <QueryProblem title="Could not verify the registry for this draft" onRetry={() => { void modelsQ.refetch(); void refsQ.refetch(); void validationQ.refetch(); }} />}
    <div className="grid gap-5 xl:grid-cols-[1.2fr_1fr]">
      <section className="rounded-2xl border border-hairline bg-white p-6 space-y-5" aria-label="Group draft">
        <label className="block text-sm font-medium">Group name<input className="studio-select mt-2 block w-full" value={draft.name} onChange={e => change({ name: e.target.value })} placeholder="support-chat" /></label>
        <label className="block text-sm font-medium">Description<input className="studio-select mt-2 block w-full" value={draft.description} onChange={e => change({ description: e.target.value })} placeholder="What this group is for" /></label>
        <label className="block text-sm font-medium">Selection strategy<select className="studio-select mt-2 block w-full" value={draft.strategy} onChange={e => change({ strategy: e.target.value })}>{STRATEGY_CATALOG.map(s => <option key={s.name}>{s.name}</option>)}</select></label>
        <p className="text-xs leading-6 text-ink-soft">{STRATEGY_CATALOG.find(s => s.name === draft.strategy)?.summary}</p>
        {STRATEGY_CATALOG.find(s => s.name === draft.strategy)?.kind === "external" && <p className="rounded-lg bg-warn/10 p-3 text-xs leading-6 text-warn">Jev also requires classifier configuration and tenant opt-in. This draft does not enable either or validate live classification.</p>}
        {draft.strategy === "bandit" && <fieldset data-testid="objective-choice"><legend className="text-sm font-medium">Optimise for</legend>
          <div role="radiogroup" aria-label="Optimise for" className="mt-2 inline-flex overflow-hidden rounded-(--radius-control) border border-hairline">
            {([["balanced", "Balanced (default)"], ["cost", "Lowest cost"]] as const).map(([v, label]) => {
              const on = (draft.objective ?? "balanced") === v;
              return <label key={v} className={`cursor-pointer border-l border-hairline px-3 py-1.5 text-xs first:border-l-0 ${on ? "bg-primary-wash font-medium text-primary-deep" : "text-ink-soft"}`}>
                <input type="radio" name="group-objective" value={v} checked={on} onChange={() => change({ objective: v })} className="sr-only" />{label}</label>;
            })}
          </div>
          <p className="mt-2 text-xs leading-6 text-ink-soft">{(draft.objective ?? "balanced") === "cost"
            ? "Lowest cost: the member with the lowest observed cost per completed call. Quality is not measured, so use members you already trust for this work."
            : "Balanced: success, latency, length and relative cost together, learned through the policy service."}</p>
        </fieldset>}
        <fieldset><legend className="text-sm font-medium">Models in this group</legend><p className="my-2 text-xs text-ink-faint">Selection order is priority order. Deselect and reselect to move a model to the end. Weights are relative, not guaranteed percentages.</p>
          <CollectionBrowser collection={members} label="group models" placeholder="Search model or provider" />
          <p className="text-xs text-ink-soft">{draft.candidates.length} selected across all pages. Filtering keeps your selection.</p>
          {members.visible.map(m => { const selected = draft.candidates.find(c => c.modelId === m.id); return <div key={m.id} className="flex flex-wrap items-center gap-3 border-b border-hairline py-3">
            <label className="min-w-0 flex-1 text-xs"><input type="checkbox" checked={!!selected} onChange={e => change({ candidates: e.target.checked ? [...draft.candidates, { modelId: m.id, weight: "1" }] : draft.candidates.filter(c => c.modelId !== m.id) })} /> <span className="break-all">{m.provider_name} / {m.model_id}</span></label>
            {selected && <label className="text-[11px] text-ink-faint">Weight<input aria-label={`Weight for ${m.model_id}`} type="number" min="1" max="2147483647" className="studio-select ml-2 w-20" value={selected.weight} onChange={e => change({ candidates: draft.candidates.map(c => c.modelId === m.id ? { ...c, weight: e.target.value } : c) })} /></label>}
          </div>; })}
          {modelsQ.isSuccess && !members.pending && members.count === 0 && <p className="text-xs">No enabled provider/model pairs. <Link className="text-primary-deep" to="/connect/models">Register models first.</Link></p>}
        </fieldset>
        <details><summary className="cursor-pointer text-sm font-medium text-primary-deep">Conditions and fallback</summary><div className="mt-4 space-y-4">
          <label className="block text-xs">Condition (SpEL)<input className="studio-select mt-2 block w-full" value={draft.when} onChange={e => change({ when: e.target.value })} /></label><p className="text-xs text-ink-faint">Optional advanced expression. The server checks condition syntax without executing it. Validate request-dependent behavior on your deployment.</p>
          <div className="block text-xs">Fallback group<SearchableSelect label="Fallback group" value={draft.downgradeTo} onChange={v => change({ downgradeTo: v })}
            options={[{ value: "", label: "No group downgrade" }, ...names.map(n => ({ value: n, label: n }))]} /></div>
          <label className="block text-xs"><input type="checkbox" checked={draft.learnedWeights} onChange={e => change({ learnedWeights: e.target.checked })} /> Use learned weights (requires the learning subsystem)</label>
          <label className="block text-xs"><input type="checkbox" checked={draft.sessionAffinity} onChange={e => change({ sessionAffinity: e.target.checked })} /> Enable session affinity (requires the gateway affinity settings)</label>
        </div></details>
      </section>
      <section className="rounded-2xl border border-hairline bg-white p-6 self-start space-y-4"><span className="studio-eyebrow">LOCAL DRAFT | RESTART REQUIRED</span><h2 className="text-lg font-semibold">Review the route</h2>
        <div className="rounded-xl bg-primary-wash p-4"><span className="text-xs text-ink-soft">Your application requests</span><code className="mt-2 block break-all text-primary-deep">{JSON.stringify({ model: draft.name || "your-group-name" })}</code></div>
        <CollectionBrowser collection={chosen} label="selected group members" />
        <ol start={chosen.page * chosen.pageSize + 1} className="list-decimal space-y-2 pl-5 text-xs">{chosen.visible.map(c => { const m = models.find(m => m.id === c.modelId); const index=draft.candidates.indexOf(c); const move=(offset:number)=>{const next=[...draft.candidates];[next[index],next[index+offset]]=[next[index+offset],next[index]];change({candidates:next});}; return <li key={c.modelId} className="break-all space-y-2">{m ? `${m.provider_name} / ${m.model_id}` : `Unavailable registration ${c.modelId}`} <span className="text-ink-faint">(weight {c.weight})</span><div className="flex flex-wrap gap-2">
        <Button size="sm" variant="outline" aria-label={`Move ${c.modelId} up`} disabled={index===0} onClick={()=>move(-1)}>Move up</Button>
        <Button size="sm" variant="outline" aria-label={`Move ${c.modelId} down`} disabled={index===draft.candidates.length-1} onClick={()=>move(1)}>Move down</Button>
        <Button size="sm" variant="outline" aria-label={`Remove registration ${c.modelId}`} onClick={()=>change({candidates:draft.candidates.filter(x=>x!==c)})}>Remove</Button>
      </div></li>; })}</ol>
        {validationQ.isFetching && <p role="status" className="text-xs">Validating the complete draft...</p>}
        <Button disabled={!yaml} onClick={() => setReview(true)}><Plus aria-hidden />Review configuration</Button>
        {errors.length > 0 && <ul className="space-y-2 text-xs text-ink-soft">{errors.map(e => <li key={e}>{e}</li>)}</ul>}
        {review && yaml && <><label className="block text-xs">Group configuration<textarea className="mt-2 h-72 w-full rounded-xl border border-hairline bg-surface p-3 font-data text-xs" readOnly value={yaml} /></label><Button variant="outline" onClick={() => { const url = URL.createObjectURL(new Blob([yaml], { type: "application/yaml" })); const a = document.createElement("a"); a.href = url; a.download = `${draft.name}-group.yaml`; a.click(); URL.revokeObjectURL(url); }}><Download aria-hidden />Download group draft</Button><p className="text-xs leading-6 text-ink-faint">Merge with existing groups, validate the configuration, restart the gateway, then verify this name in Current settings and test with an authorized key. Export does not prove runtime readiness.</p></>}
        <p className="text-xs text-ink-faint">{names.length} existing groups. Existing group definitions are never overwritten here.</p>
      </section>
    </div>
  </div>;
}
