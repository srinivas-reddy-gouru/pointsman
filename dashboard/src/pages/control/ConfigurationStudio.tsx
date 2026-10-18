import { gatewayCeilingGuidance } from "@/lib/settingPresentation";
import { releaseFromDrafts, downloadText } from "@/lib/delivery";
import { ControlWorkspaces } from "@/components/control/ControlWorkspaces";
import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { ArrowRight, ArrowUpRight, Check, ChevronRight, Copy, Download, FlaskConical, Layers3, RotateCcw, Search, SlidersHorizontal } from "lucide-react";
import { control, type ConfigEntry, type EffectiveConfig } from "@/lib/control";
import { readableValue } from "@/lib/settingPresentation";
import { CONFIG_AREAS, SETTING_GUIDES, exportDraft, flattenConfig, parseDraft, reviewDraft, settingTitle, settingValue, type ConfigArea, type Drafts } from "@/lib/configStudio";
import { ConfigCard, MutabilityBadge, SettingTechnicalDetails } from "@/components/control/ConfigEntry";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Dialog, DialogContent, DialogDescription, DialogTitle } from "@/components/ui/dialog";
import { cn } from "@/lib/utils";
import { BudgetSandbox, CacheSandbox } from "@/components/control/ConfigurationSandboxes";

export default function ConfigurationStudio() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  return <>
    {q.isError && <QueryProblem title="Could not load current configuration" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data ? <Studio config={q.data} fetchedAt={q.dataUpdatedAt} fetching={q.isFetching} verified={!q.isError} refresh={() => void q.refetch()} />
      : !q.isError && <QueryLoading label="Reading the gateway's effective configuration..." />}
  </>;
}

function Studio({ config, fetchedAt, fetching, verified, refresh }: { config: EffectiveConfig; fetchedAt: number; fetching: boolean; verified: boolean; refresh: () => void }) {
  const [params, setParams] = useSearchParams();
  const area: ConfigArea = CONFIG_AREAS.some((a) => a.id === params.get("area")) ? params.get("area") as ConfigArea : "routing";
  const [search, setSearch] = useState("");
  const [selected, setSelected] = useState<string | null>(null);
  const [drafts, setDrafts] = useState<Drafts>({});
  const [reviewOpen, setReviewOpen] = useState(false);
  const [filter, setFilter] = useState<"all" | "boot" | "live" | "refreshable">("all");
  const all = useMemo(() => flattenConfig(config), [config]);
  const rows = reviewDraft(config, drafts);
  const visible = all.filter((e) => (search.trim() || e.area === area) && (filter === "all" || e.mutability === filter)
    && `${e.key} ${e.description} ${settingTitle(e.key)}`.toLowerCase().includes(search.trim().toLowerCase()));
  const current = visible.find((e) => e.key === selected) ?? visible[0];
  const currentArea = CONFIG_AREAS.find((a) => a.id === area)!;
  const dirty = rows.length > 0;

  useEffect(() => {
    if (!dirty) return;
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = ""; };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [dirty]);

  function setArea(id: ConfigArea) { setParams({ area: id }, { replace: true }); setSearch(""); setFilter("all"); setSelected(null); }
  function change(entry: ConfigEntry, raw: string) {
    const parsed = parseDraft(entry, raw);
    setDrafts((before) => {
      const next = { ...before };
      if (!parsed.error && parsed.value === entry.value) delete next[entry.key];
      else next[entry.key] = { before: before[entry.key]?.before ?? entry.value, raw };
      return next;
    });
  }
  function remove(key: string) { setDrafts((old) => { const next = { ...old }; delete next[key]; return next; }); }

  return <div className="studio-page space-y-7">
    <ControlWorkspaces active="studio" />
    <header className="studio-hero">
      <div className="studio-intro-copy relative z-10">
        <div className="studio-eyebrow"><span className="flex size-6 items-center justify-center rounded-lg bg-primary/10"><SlidersHorizontal className="size-3.5" aria-hidden /></span> CONFIGURE WITH CONFIDENCE</div>
        <h1 className="mt-4 text-3xl font-semibold tracking-[-0.045em] text-ink sm:text-[38px]">Your gateway. <span className="text-ink-soft">Less guesswork.</span></h1>
        <p className="mt-3 max-w-xl text-sm leading-6 text-ink-soft">Your configuration workbench. Understand the current values, explore a local draft, then review a deployable difference. Nothing is applied from this page.</p>
        <div className="mt-5 flex flex-wrap items-center gap-3">
          <Button asChild><Link to="/control/canvas"><FlaskConical aria-hidden />Trace a request<ArrowUpRight aria-hidden /></Link></Button>
          <span className="text-xs text-ink-soft">Drafts are local | gateway settings stay unchanged</span>
        </div>
      </div>
      <aside className="studio-session" aria-label="Configuration draft workflow">
        <div className="studio-session-heading"><span className="studio-eyebrow">YOUR WORK SESSION</span><span className="studio-local-badge">Local only</span></div>
        <ol>
          <li><span className="session-step">01</span><div><strong>Understand the baseline</strong><p>{all.length} reported settings | {verified ? "Latest fetch succeeded" : "Fetch needs attention"}</p></div></li>
          <li><span className="session-step">02</span><div><strong>Try a different value</strong><p>{rows.length} draft change{rows.length === 1 ? "" : "s"} | gateway unchanged</p></div></li>
          <li><span className="session-step">03</span><div><strong>Review, then deploy</strong><p>Export a partial configuration. Apply it using the setting's activation method.</p></div></li>
        </ol>
      </aside>
    </header>

    <div className="grid grid-cols-2 gap-3 xl:grid-cols-4" aria-label="Configuration areas">
      {CONFIG_AREAS.map((a, i) => <button key={a.id} type="button" onClick={() => setArea(a.id)} aria-pressed={area === a.id && !search}
        className={cn("studio-area group", area === a.id && !search && "studio-area-selected")}>
        <span className="flex items-center justify-between"><span className="font-data text-[11px] text-ink-faint">0{i + 1}</span><ArrowUpRight className="size-4 text-ink-faint group-hover:text-primary" aria-hidden /></span>
        <span className="mt-4 block text-base font-semibold">{a.label}</span><span className="mt-1 block text-xs leading-5 text-ink-soft">{a.description}</span>
        <span className="mt-4 block text-[11px] text-ink-faint">{config[a.id].length} reported settings</span>
      </button>)}
    </div>

    {area === "cache" && !search && <CacheSandbox threshold={config.cache.find((e) => e.key === "pointsman.cache.modalities.text.threshold")} onDraft={change} />}
    {area === "budgets" && !search && <BudgetSandbox />}
    {area === "routing" && !search && <div className="studio-callout flex flex-wrap items-center justify-between gap-4">
      <div className="flex gap-3"><div className="studio-icon"><Layers3 aria-hidden className="size-5" /></div><div><h2 className="font-medium text-sm">What if a provider goes down?</h2><p className="mt-1 text-xs leading-5 text-ink-soft">Rehearse routing changes and inspect the fallback path with the existing routing tools.</p></div></div>
      <Button asChild variant="outline"><Link to="/control/routing?tab=rehearse">Open routing rehearsal<ArrowRight aria-hidden /></Link></Button>
    </div>}
    {area === "guardrails" && !search && <div className="studio-callout flex flex-wrap items-center justify-between gap-4">
      <div><h2 className="font-medium text-sm">Try the rule before changing the policy.</h2><p className="mt-1 text-xs leading-5 text-ink-soft">The guardrail editor uses the server's dry run and shows the effective policy at each scope.</p></div>
      <Button asChild variant="outline"><Link to="/control/guardrails">Open guardrails<ArrowRight aria-hidden /></Link></Button>
    </div>}

    <section className="studio-workbench" aria-label="Settings workbench">
      <header className="flex flex-wrap items-center justify-between gap-3 border-b border-hairline p-5">
        <div><h2 className="font-semibold">{search ? "Search all configuration" : `${currentArea.label} settings`}</h2><p className="mt-1 text-xs text-ink-faint">Fetched {new Date(fetchedAt).toLocaleTimeString()} | this gateway's effective values</p></div>
        <Button variant="outline" size="sm" onClick={refresh} disabled={fetching}><RotateCcw aria-hidden />{fetching ? "Fetching..." : "Fetch current values"}</Button>
      </header>
      <div className="flex flex-wrap items-center gap-3 border-b border-hairline px-5 py-3">
        <div className="relative min-w-48 flex-1"><Search className="pointer-events-none absolute left-3 top-3 size-4 text-ink-faint" aria-hidden /><Input type="search" aria-label="Search settings" placeholder="Search by name, key, or what it does..." className="pl-9" value={search} onChange={(e) => setSearch(e.target.value)} /></div>
        <select aria-label="Filter by application mode" value={filter} onChange={(e) => setFilter(e.target.value as typeof filter)} className="studio-select">
          <option value="all">All application modes</option><option value="boot">Restart required</option><option value="refreshable">Operator refresh</option><option value="live">Runtime value</option>
        </select>
      </div>
      {visible.length === 0 ? <div role="status" className="p-12 text-center text-sm text-ink-soft">No settings match. Try a broader search or another application mode.</div> : <div className="grid lg:grid-cols-[minmax(240px,0.95fr)_minmax(0,1.4fr)]">
        <div className="max-h-[480px] overflow-y-auto border-b border-hairline p-2 lg:border-b-0 lg:border-r" aria-label="Settings">
          {visible.map((entry) => <button key={entry.key} type="button" aria-pressed={current?.key === entry.key} onClick={() => setSelected(entry.key)}
            className={cn("studio-setting-row", current?.key === entry.key && "studio-setting-selected")}>
            <span className="min-w-0"><span className="block text-[13px] font-medium capitalize">{settingTitle(entry.key)}</span><span className="mt-1 block text-[11px] text-ink-faint">{entry.mutability === "boot" ? "Restart required" : entry.mutability === "refreshable" ? "Operator refresh" : "Runtime setting"}</span></span>
            <span className="flex shrink-0 items-center gap-2">{drafts[entry.key] && <span className="size-1.5 rounded-full bg-primary" aria-label="Has draft change" />}<ChevronRight className="size-3.5 text-ink-faint" aria-hidden /></span>
          </button>)}
        </div>
        {current && <SettingDetail key={current.key} entry={current} draft={drafts[current.key]} onChange={(raw) => change(current, raw)} onRemove={() => remove(current.key)} />}
      </div>}
    </section>

    <div className={cn("studio-review-bar", dirty && "studio-review-bar-active")}>
      <div className="flex items-center gap-3"><span className="studio-draft-count">{rows.length}</span><div><p className="text-sm font-medium">{dirty ? "Your change set" : "A clear path from idea to change"}</p><p className="mt-0.5 text-xs text-ink-soft">{dirty ? "Review and export before leaving this page; drafts are not saved." : "Choose a setting, try a value, then review the difference."}</p></div></div>
      <div className="flex gap-2">{dirty && <Button variant="ghost" size="sm" onClick={() => setDrafts({})}>Discard drafts</Button>}<Button disabled={!dirty} onClick={() => setReviewOpen(true)}>Review {dirty ? rows.length : ""} change{rows.length === 1 ? "" : "s"}<ArrowRight aria-hidden /></Button></div>
    </div>
    <Dialog open={reviewOpen} onOpenChange={setReviewOpen}><DialogContent className="max-w-2xl max-h-[85vh] overflow-y-auto"><DialogTitle>Review your configuration draft</DialogTitle><DialogDescription>This is a partial configuration file, not an applied change. Server startup validation remains authoritative.</DialogDescription>
      <DraftReview config={config} drafts={drafts} remove={remove} verified={verified} />
    </DialogContent></Dialog>
  </div>;
}

function SettingDetail({ entry, draft, onChange, onRemove }: { entry: ConfigEntry & { area: ConfigArea }; draft?: Drafts[string]; onChange: (raw: string) => void; onRemove: () => void }) {
  const guide = SETTING_GUIDES[entry.key];
  const editable = guide && (typeof entry.value === "number" || typeof entry.value === "boolean");
  const parsed = draft ? parseDraft(entry, draft.raw) : null;
  const conflict = draft && JSON.stringify(draft.before) !== JSON.stringify(entry.value);
  const path = CONFIG_AREAS.find((a) => a.id === entry.area)?.path ?? "/control/canvas";
  return <div className="min-w-0 p-5 sm:p-7">
    <div className="flex flex-wrap items-center justify-between gap-2"><span className="studio-eyebrow">SETTING DETAILS</span><MutabilityBadge mutability={entry.mutability} /></div>
    <h3 className="mt-4 text-xl font-semibold capitalize tracking-tight">{settingTitle(entry.key)}</h3>
    <p className="mt-4 text-sm leading-6 text-ink-soft">{guide?.effect ?? entry.description}</p>
    <div className="mt-5 rounded-xl border border-hairline bg-surface p-4"><span className="text-[11px] font-medium uppercase tracking-wider text-ink-faint">Current value</span><div className="mt-2 max-h-40 overflow-auto break-words font-data text-lg">{readableValue(entry)}</div><p className="mt-2 text-xs text-ink-faint">{entry.source === "runtime-holder" ? "Loaded platform rules" : entry.source === "env-override" ? "Environment override" : entry.source === "yaml" ? "Gateway configuration" : "Built-in default"}{guide?.unit ? ` | ${guide.unit}` : ""}</p></div>
    {editable ? <div className="mt-5">
      <label htmlFor="studio-value" className="text-sm font-medium">Try a different value{guide?.unit ? ` (${guide.unit})` : ""} <span className="ml-1 text-xs font-normal text-primary-deep">Local draft</span></label>
      {typeof entry.value === "boolean" ? <select id="studio-value" value={draft?.raw ?? String(entry.value)} onChange={(e) => onChange(e.target.value)} className="studio-select mt-2 w-full"><option value="true">On</option><option value="false">Off</option></select>
        : <Input id="studio-value" className="mt-2 font-data" inputMode="decimal" value={draft?.raw ?? String(entry.value)} onChange={(e) => onChange(e.target.value)} aria-invalid={!!parsed?.error} aria-describedby="studio-value-help" />}
      <p id="studio-value-help" className={cn("mt-2 text-xs leading-5", parsed?.error ? "text-danger" : "text-ink-soft")}>{parsed?.error ?? guide.effect}</p>
      {conflict && <p role="alert" className="mt-3 text-xs text-danger">The gateway value changed after this draft began. Discard this draft and review the new baseline.</p>}
      {draft && <Button variant="ghost" size="sm" className="mt-2" onClick={onRemove}><RotateCcw aria-hidden />Reset to current value</Button>}
      <p className="mt-4 border-t border-hairline pt-3 text-xs leading-5 text-ink-faint">{entry.mutability === "boot" ? "Apply through operator configuration and restart the gateway." : entry.mutability === "refreshable" ? "Apply through operator configuration and the documented refresh procedure." : "This value supports an operator runtime update. This studio prepares a file; it does not call management endpoints."} Fetch current values after applying to verify the result.</p>
    </div> : <div className="mt-5"><p className="text-xs leading-5 text-ink-soft">This setting is inspect-only in the studio. Use its dedicated tools to understand or configure it.</p><Button asChild variant="link" className="mt-2 px-0"><Link to={path}>Open dedicated tools<ArrowRight aria-hidden /></Link></Button></div>}
    {gatewayCeilingGuidance(entry.key) && <p className="mt-3 text-sm leading-6 text-ink-soft">{gatewayCeilingGuidance(entry.key)}</p>}
    <SettingTechnicalDetails entry={entry} includeDescription />
  </div>;
}

function DraftReview({ config, drafts, remove, verified }: { config: EffectiveConfig; drafts: Drafts; remove: (key: string) => void; verified: boolean }) {
  const rows = reviewDraft(config, drafts);
  const valid = verified && rows.length > 0 && !rows.some((r) => r.error || r.conflict);
  const text = valid ? exportDraft(config, drafts) : "";
  const [copiedText, setCopiedText] = useState<string | null>(null);
  const [copyError, setCopyError] = useState(false);
  async function copy() { try { await navigator.clipboard.writeText(text); setCopiedText(text); setCopyError(false); } catch { setCopyError(true); } }
  function download() {
    const url = URL.createObjectURL(new Blob([text], { type: "text/yaml;charset=utf-8" }));
    const a = document.createElement("a"); a.href = url; a.download = "pointsman-draft.yml"; a.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  return <div className="space-y-4">
    {!verified && <p role="alert" className="text-sm text-danger">Fetch current values successfully before exporting. Your drafts are still here.</p>}
    <ConfigCard title="Current and proposed values">
      {rows.map((r) => <div key={r.key} className="border-b border-hairline p-4 last:border-b-0"><div className="flex items-start justify-between gap-3"><div className="min-w-0"><p className="text-sm font-medium">{settingTitle(r.key)}</p><code className="break-all text-[10px] text-ink-faint">{r.key}</code></div><Button variant="ghost" size="sm" onClick={() => remove(r.key)} aria-label={`Remove ${settingTitle(r.key)}`}>Remove</Button></div><p className="mt-2 break-words font-data text-sm">{settingValue(r.draft.before)} <span className="text-ink-faint">to</span> {r.error ? r.draft.raw : settingValue(r.value)}</p>{r.entry && <div className="mt-2"><MutabilityBadge mutability={r.entry.mutability} /></div>}{(r.error || r.conflict) && <p role="alert" className="mt-2 text-xs text-danger">{r.error ?? "Current value changed. Remove this draft and start from the new value."}</p>}{r.entry?.source === "env-override" && <p className="mt-2 text-xs text-warn">An environment override is active. A YAML change alone may not take effect.</p>}</div>)}
    </ConfigCard>
    {valid && <><label htmlFor="draft-yaml" className="block text-xs font-medium">Partial YAML | review before deployment</label><textarea id="draft-yaml" readOnly value={text} className="min-h-52 w-full rounded-xl border border-hairline bg-surface p-4 font-data text-xs leading-6" /></>}
    <p className="text-xs leading-5 text-ink-soft">Values receive local type and range checks, not server validation. Review interactions, test on a disposable deployment, then apply through your normal change process. These drafts are cleared when you leave the studio. Download the delivery review before leaving; import it in Configuration delivery for rollback values and fresh effective-state comparison.</p>
    {copyError && <p role="alert" className="text-xs text-danger">Clipboard unavailable. Select the YAML above or download the file.</p>}
    <div className="flex flex-wrap justify-end gap-2"><Button variant="outline" disabled={!valid} onClick={() => void copy()}>{copiedText === text && text ? <Check aria-hidden /> : <Copy aria-hidden />}{copiedText === text && text ? "Copied" : "Copy YAML"}</Button><Button variant="outline" disabled={!valid} onClick={() => downloadText("pointsman-review.json", JSON.stringify(releaseFromDrafts(config, drafts), null, 2))}>Download delivery review</Button><Button disabled={!valid} onClick={download}><Download aria-hidden />Download draft</Button></div>
  </div>;
}
