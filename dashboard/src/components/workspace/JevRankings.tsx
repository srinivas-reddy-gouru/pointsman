import { models as modelApi } from "@/lib/registry";
import { useRegistryPage } from "@/lib/useRegistryPage";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useMemo, useState } from "react";
import { ArrowUp, ArrowDown, Plus, X } from "lucide-react";
import type { Model } from "@/lib/registry";
import { JEV_TASKS, type JevDraft } from "@/lib/jevSetup";
import { Button } from "@/components/ui/button";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "./CollectionBrowser";

const TASK_COPY = {
  code: "Write, explain and debug code", summarize: "Condense documents and conversations",
  extract: "Turn text into structured information", chat: "Everyday conversational requests",
  reasoning: "Work through multi-step problems", knowledge: "Answer factual questions",
};
type Props = { remote?: boolean; availableIds?: string[]; models: Model[]; rankings: JevDraft["rankings"]; onChange: (rankings: JevDraft["rankings"]) => void };
export function JevRankings(props: Props) {
  return props.remote ? <RemoteRankings {...props} /> : <RankingEditor {...props} />;
}
function RemoteRankings(props: Props) {
  const server = useRegistryPage("jev-model-choices", (page, size, search) => modelApi.page(page, size, search, true), true, 10);
  return <RankingEditor {...props} server={server} />;
}
function RankingEditor({ models, rankings, onChange, remote = false, availableIds, server }: Props & { server?: ReturnType<typeof useRegistryPage<Model>> }) {
  const [task, setTask] = useState<typeof JEV_TASKS[number]>("code");
  const rows = server ? server.visible : models;
  const ranked = (rankings[task] ?? "").split(",").filter(Boolean);
  const index = useMemo(() => {
    const map = new Map<string, Set<string>>();
    for (const m of rows) if (m.enabled) {
      if (!map.has(m.model_id)) map.set(m.model_id, new Set());
      map.get(m.model_id)!.add(m.provider_name);
    }
    return Array.from(map, ([id, providers]) => ({ id, providers: [...providers].sort() })).sort((a, b) => a.id.localeCompare(b.id));
  }, [rows]);
  const localAvailable = useCollection(index.filter(m => !ranked.includes(m.id)), m => `${m.id} ${m.providers.join(" ")}`, 10);
  const available = server ? { ...server, visible: index.filter(m => !ranked.includes(m.id)) } : localAvailable;
  const selected = useCollection(ranked.map((id, rank) => ({ id, rank })), m => m.id, 10);
  const update = (ids: string[]) => onChange({ ...rankings, [task]: ids.join(",") });
  const move = (i: number, direction: number) => {
    const next = [...ranked]; [next[i], next[i + direction]] = [next[i + direction], next[i]]; update(next);
  };
  return <section className="jev-workbench" aria-label="Task ranking workspace">
    <div className="jev-task-rail" aria-label="Choose a task">
      {JEV_TASKS.map(t => <button type="button" key={t} aria-label={`Select ${t} task`} aria-pressed={t === task}
        onClick={() => { setTask(t); selected.setSearch(""); available.setPage(0); }}>
        <span className="capitalize font-medium">{t}</span><span className="text-xs">{(rankings[t] ?? "").split(",").filter(Boolean).length || "Fallback"}</span>
      </button>)}
    </div>
    <div className="jev-task-editor">
      <header><h3 className="text-lg font-semibold capitalize">{task}</h3><p className="text-sm text-ink-soft">{TASK_COPY[task]}</p></header>
      <p className="text-xs leading-5 text-ink-soft">Rank model IDs in preference order. Providers shown below identify registrations; Jev does not select a specific provider. Request eligibility and budgets still apply.</p>
      <div className="jev-ranking-columns">
        <section aria-label="Ranked models"><h4 className="font-medium text-sm">Preferred order | {ranked.length}</h4>
          {(ranked.length > 10 || selected.search) && <CollectionBrowser collection={selected} label="ranked models" />}
          {ranked.length === 0 && <p className="jev-empty">No ranking yet. This task uses the eligible fallback path.</p>}
          <ol className="mt-3 space-y-2">
            {selected.visible.map(({ id, rank }) => <li key={id} className="jev-ranked-row">
              <span className="jev-rank" aria-label={`Priority ${rank + 1}`}>{rank + 1}</span>
              <div className="min-w-0 flex-1"><span className="break-all text-sm">{id}</span>
                {!(remote ? availableIds?.includes(id) : index.some(m => m.id === id)) && <p className="text-xs text-danger">{remote && !availableIds ? "Checking availability..." : "Unavailable or disabled. Remove before export."}</p>}</div>
              <div className="flex">
                <Button type="button" variant="ghost" size="sm" disabled={rank === 0} aria-label={`Move ${id} up in ${task}`} onClick={() => move(rank, -1)}><ArrowUp size={14} /></Button>
                <Button type="button" variant="ghost" size="sm" disabled={rank === ranked.length - 1} aria-label={`Move ${id} down in ${task}`} onClick={() => move(rank, 1)}><ArrowDown size={14} /></Button>
                <Button type="button" variant="ghost" size="sm" aria-label={`Remove ${id} from ${task}`} onClick={() => update(ranked.filter(m => m !== id))}><X size={14} /></Button>
              </div>
            </li>)}
          </ol>
        </section>
        <section aria-label="Model library"><h4 className="font-medium text-sm">Find an enabled model</h4>
          <CollectionBrowser collection={available} label="Jev models" placeholder="Search model ID or provider" />
          {server && server.query.isPending && <p role="status">Loading model choices...</p>}
          {server && server.query.isError && <QueryProblem title="Could not load model choices" onRetry={() => void server?.query.refetch()} />}
          {remote && <p className="text-xs text-ink-faint">Counts refer to registrations. Already-ranked IDs are hidden from this page.</p>}
          <div className="divide-y divide-hairline">{available.visible.map(m => <div key={m.id} className="flex items-center gap-3 py-3">
            <div className="min-w-0 flex-1"><p className="break-all text-sm font-medium">{m.id}</p><p className="text-xs text-ink-soft truncate" title={m.providers.join(", ")}>{m.providers.slice(0, 2).join(", ")}{m.providers.length > 2 ? ` +${m.providers.length - 2} more` : ""}</p></div>
            <Button type="button" variant="outline" size="sm" aria-label={`Add ${m.id} to ${task}`} onClick={() => update([...ranked, m.id])}><Plus size={14} />Add</Button>
          </div>)}</div>
        </section>
      </div>
    </div>
  </section>;
}
