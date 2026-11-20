import { useCatalogPage } from "@/lib/useCatalogPage";
import { Dialog, DialogContent, DialogTitle, DialogDescription } from "@/components/ui/dialog";
import { SignalMotion } from "@/components/control/SignalMotion";
import { ControlWorkspaces } from "@/components/control/ControlWorkspaces";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { ArrowRight, Check, Play, SlidersHorizontal, Fingerprint, KeyRound, Boxes, Gauge, ShieldCheck, DatabaseZap, Route, PlugZap, BrainCircuit } from "lucide-react";
import { Button } from "@/components/ui/button";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { cn } from "@/lib/utils";
import { control, type EffectiveConfig } from "@/lib/control";
import { registrySummary, type RegistrySummary } from "@/lib/registry";
import { bandit } from "@/lib/bandit";
import { hierarchy } from "@/lib/hierarchy";
import { parseGroups, simulate, type SimResult } from "@/pages/control/routeSim";
import {
  assembleVerdicts, firstRunSteps, firstRunVisible, STAGES,
  type Probe, type StageId, type StageVerdict,
} from "@/pages/control/canvasStages";
import LimitGates from "@/pages/control/LimitGates";
import LadderWhatIf from "@/pages/control/LadderWhatIf";

/**
 * Control > Canvas - the configuration revamp's centerpiece (Phase 1).
 *
 * <p>A conceptual map of nine gateway concerns. Refusals and cache hits can exit early;
 * stage order is illustrated, not measured. Each node opens an inspector with the module's
 * explanation and a link to its settings. On top sits the standing probe - describe a request and trace it, and every stage
 * answers with what current configuration says it would do.
 *
 * <p><b>No provider call is made.</b> The guardrail stage sends the trace message to {@code POST /admin/guardrails/dry-run}, the server's own
 * side-effect-free walk of the real chain. Everything else is derived client-side under routeSim's
 * discipline: what cannot be checked honestly says so, and no stage ever shows an invented green.
 *
 * <p><b>Why the pipeline uses ordered cards rather than the routeGraph canvas.</b> The pitch imagined
 * reusing RouteFlow's pan/zoom machinery, but that geometry exists for BRANCHING graphs - cables,
 * ports, drag. A pipeline is linear; numbered cards keep the order legible across viewport sizes. The stage
 * nodes keep RouteFlow's visual vocabulary so the two read as one family.
 */

const STAGE_ICONS = [Fingerprint, KeyRound, Boxes, Gauge, ShieldCheck, DatabaseZap, Route, PlugZap, BrainCircuit];
const STAGE_HINTS = ["Who is calling?", "What can they access?", "Can the model handle it?", "Is there room to proceed?", "Does the policy allow it?", "Can an answer be reused?", "Which model should serve?", "Where is the call sent?", "What can the router learn?"];

const TASK_TYPES = ["", "code", "summarize", "extract", "chat", "reasoning"];

const CHIP: Record<StageVerdict["status"], string> = {
  ok: "bg-ok/12 text-[#0c7a5c]",
  warn: "bg-warn/12 text-[#9a6516]",
  stop: "bg-danger/10 text-danger",
  unknown: "bg-surface text-ink-soft border border-hairline",
};

export default function Canvas() {
  const [motion, setMotion] = useState(true);
  const configQ = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  const inventory = useQuery({ queryKey: ["registry-summary"], queryFn: registrySummary });
  const catalog = useCatalogPage(undefined,true,"all",{});
  const beliefQ = useQuery({ queryKey: ["bandit-state"], queryFn: () => bandit.page(0, 1, ""), refetchInterval: 10_000 });
  const orgsQ = useQuery({ queryKey: ["orgs", "canvas"], queryFn: () => hierarchy.orgs({ size: 1 }) });

  /*
   * A probe is shareable: /control/canvas?model=chat-balanced&task=chat&trace=1&stage=route
   * reproduces it - assembled probe, traced verdicts, stage panel open. "Look what our config
   * does to this request" becomes a link instead of a screenshot and three sentences. Params seed
   * the initial state only; from there the page is interactive as ever.
   */
  const [params] = useSearchParams();
  const [model, setModel] = useState(() => params.get("model") ?? "");
  const [taskType, setTaskType] = useState(() => {
    const t = params.get("task");
    return t && TASK_TYPES.includes(t) ? t : "";
  });
  const [message, setMessage] = useState(() =>
    params.get("message") ?? "Summarize our Q3 incident report in three bullets.");
  const [wantsTools, setWantsTools] = useState(() => params.get("tools") === "1");
  /*
   * Tracing stores the SNAPSHOT of what was traced, and the verdicts derive from it - the sim via
   * useMemo, the dry run via a query keyed on it. No effect syncs anything: ?trace=1 simply seeds
   * this state, so a shared link is traced on arrival by construction. `n` makes every Trace
   * click a fresh key, so re-tracing after a config edit refetches rather than replaying a cache.
   */
  const [tracedProbe, setTracedProbe] = useState<
    { model: string; headers: Record<string, string>; message: string; wantsTools: boolean; n: number } | null
  >(() => params.get("trace") !== "1" ? null : {
    model: params.get("model") ?? "",
    headers: ((): Record<string, string> => {
      const t = params.get("task");
      return t && TASK_TYPES.includes(t) ? { "X-Task-Type": t } : {};
    })(),
    message: params.get("message") ?? "Summarize our Q3 incident report in three bullets.",
    wantsTools: params.get("tools") === "1",
    n: 0,
  });
  const traced = tracedProbe != null;
  const [selected, setSelected] = useState<StageId | null>(() => {
    const st = params.get("stage");
    return STAGES.some((x) => x.id === st) ? (st as StageId) : null;
  });

  const dryRunQ = useQuery({
    queryKey: ["canvas-dryrun", tracedProbe?.message, tracedProbe?.n],
    queryFn: () => control.dryRun([{ role: "user", content: tracedProbe!.message }]),
    enabled: traced,
    retry: false,
  });

  const config = configQ.data ?? null;
  const orgs = orgsQ.data?.items ?? [];
  const groups = useMemo(() => (config ? parseGroups(config.routing) : []), [config]);
  const sim = useMemo<SimResult | null>(
    () => (tracedProbe && config
      ? simulate(config.routing, { model: tracedProbe.model, headers: tracedProbe.headers })
      : null),
    [tracedProbe, config],
  );

  const currentProbe: Probe = { model, taskType, message, wantsTools, headers: taskType ? { "X-Task-Type": taskType } : {} };
  const probe: Probe = tracedProbe ? { ...tracedProbe, taskType: tracedProbe.headers["X-Task-Type"] ?? "" } : currentProbe;
  const changedSinceTrace = tracedProbe && (tracedProbe.model !== model || tracedProbe.message !== message
    || tracedProbe.wantsTools !== wantsTools || (tracedProbe.headers["X-Task-Type"] ?? "") !== taskType);
  const verdicts = assembleVerdicts({
    probe,
    sim,
    dryRun: dryRunQ.data ?? null,
    dryRunFailed: dryRunQ.isError,
    config,
    providers: null,
    models: null,
    belief: beliefQ.data ?? null,
  });

  if (inventory.data) {
    const info = inventory.data;
    verdicts.provider = { status: info.enabledProviders === 0 ? "stop" : info.missingCredentials > 0 ? "warn" : "ok",
      text: info.enabledProviders === 0 ? "no provider enabled" : info.missingCredentials > 0 ? `${info.missingCredentials} missing credentials` : `${info.enabledProviders} enabled providers`,
      because: `Database inventory has ${info.providers} providers; runtime registry v${info.registryVersion} reports ${info.missingCredentials} enabled providers with unresolved credentials. Enabled does not mean healthy.` };
    if (probe.wantsTools) verdicts.capability = { status: info.runtimeTools === 0 ? "stop" : "ok",
      text: `${info.runtimeTools} serviceable model IDs declare tools`,
      because: `Runtime registry v${info.registryVersion}: ${info.runtimeTools} of ${info.runtimeModels} model IDs declare tool capability. The caller's effective allow-set can narrow this further.` };
  }

  function trace() {
    setTracedProbe((prev) => ({ model, headers: currentProbe.headers, message, wantsTools, n: (prev?.n ?? -1) + 1 }));
  }

  /* first run: keys_count rows may be null (unknown) - only claim a sum built from real numbers */
  const keysTotal = orgsQ.data?.total_items === 1 && orgs.length === 1 ? orgs[0].keys_count : null;
  const steps = firstRunSteps(null, null, keysTotal).map((step, i) => i < 2 ? { ...step, done: inventory.data ? (i === 0 ? inventory.data.providers : inventory.data.models) > 0 : null } : step);
  const showFirstRun = !inventory.isLoading && firstRunVisible(steps);

  const selectedMeta = STAGES.find((s) => s.id === selected);

  return (
    <div className="canvas-workspace mx-auto max-w-[1280px]">
      <ControlWorkspaces active="canvas" />
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Control <span aria-hidden>/</span> <span className="font-medium text-ink">Canvas</span>
      </div>
      <div className="mb-1 flex items-baseline gap-2.5 flex-wrap">
        <PageTitle page="canvas" className="text-[23px] font-semibold tracking-tight text-ink">Canvas</PageTitle>
        <span className="font-data text-[12px] text-ink-faint">the request's journey, end to end</span>
        <Button asChild variant="outline" size="sm" className="ml-auto"><Link to="/control/studio"><SlidersHorizontal aria-hidden />Configuration studio</Link></Button>
      </div>
      <p className="mb-4 max-w-[72ch] text-[13.5px] leading-relaxed text-ink-soft">
        See the gateway as a connected system. Select a stage to understand its role, or describe a
        request to inspect what the current configuration can tell you. This is a conceptual
        journey: refusals and cache hits can exit early; not every request reaches every stage.
      </p>

      {showFirstRun && <FirstRun steps={steps} />}
      {configQ.isError && <QueryProblem title="Could not fetch configuration for the trace" stale={!!config} onRetry={() => void configQ.refetch()} />}
      <div className="mb-3 flex flex-wrap items-center gap-2 text-xs">
        <span className="mr-1 text-ink-faint">Start with an example</span>
        <Button variant="outline" size="sm" onClick={() => { setModel(groups[0]?.name ?? ""); setTaskType("summarize"); setWantsTools(false); setMessage("Summarize our incident report in three bullets."); }}>Summarization</Button>
        <Button variant="outline" size="sm" onClick={() => { setModel(groups[0]?.name ?? ""); setTaskType("code"); setWantsTools(true); setMessage("Find the failing deployment using the available tools."); }}>Tool-using request</Button>
      </div>

      {/* ── the probe ── */}
      <div className="canvas-probe mb-4 flex flex-wrap items-center gap-2 rounded-(--radius-control) border border-hairline bg-surface px-3 py-2.5">
        <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">Probe</span>
        <input list="canvas-models" aria-label="Model or routing group" data-testid="probe-model" value={model}
          onChange={(e) => { setModel(e.target.value); catalog.setSearch(e.target.value); }} placeholder="model or group name"
          className="w-44 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
        <datalist id="canvas-models">
          {groups.map((g) => <option key={g.name} value={g.name}>group</option>)}
          {catalog.visible.map(m => <option key={m.id} value={m.id} />)}
        </datalist>
        <select aria-label="Task type" data-testid="probe-tasktype" value={taskType} onChange={(e) => setTaskType(e.target.value)}
          className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
          {TASK_TYPES.map((t) => <option key={t} value={t}>{t === "" ? "no task type" : `X-Task-Type: ${t}`}</option>)}
        </select>
        <input aria-label="Trace message" data-testid="probe-message" value={message} onChange={(e) => setMessage(e.target.value)}
          placeholder="the message the guardrails will see"
          className="min-w-56 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
        <label className="flex items-center gap-1.5 text-[12px] text-ink-soft">
          <input type="checkbox" data-testid="probe-tools" checked={wantsTools}
            onChange={(e) => setWantsTools(e.target.checked)}
            className="size-3.5 accent-[var(--color-primary)]" />
          asks for tools
        </label>
        <button type="button" data-testid="probe-trace" onClick={trace} disabled={!config || configQ.isError || dryRunQ.isFetching}
          className="inline-flex items-center gap-1.5 rounded-(--radius-control) bg-primary px-3.5 py-1.5 text-[12.5px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
          <Play aria-hidden className="size-3.5" /> Trace
        </button>
        <span className="text-[11px] text-ink-faint">No provider call | includes a gateway policy dry run*</span>
      </div>
      {changedSinceTrace && <p role="status" className="mb-3 rounded-lg border border-warn/20 bg-warn/5 px-3 py-2 text-xs text-warn">Inputs changed. The results below belong to your last trace; trace again to update them.</p>}

      {/* ── the pipeline ── */}
      <section className="journey-map" aria-label="Request journey" data-motion={motion}>
        <div className="signal-toolbar"><div><h2>Inside the gateway</h2><p>Conceptual map | signals illustrate order, not live traffic</p></div><SignalMotion playing={motion} onChange={setMotion} /></div>
        <div className={cn("journey-grid", traced && "traced")} data-testid="pipeline">
          {STAGES.map((s, i) => {
            const v = verdicts[s.id];
            const Icon = STAGE_ICONS[i];
            return (
              <div key={s.id} className={`journey-cell journey-cell-${i + 1}`}>
                <button type="button" data-testid={`stage-${s.id}`}
                  onClick={() => setSelected(selected === s.id ? null : s.id)}
                  aria-expanded={selected === s.id}
                  aria-haspopup="dialog"
                  className={cn(
                    "journey-node relative block h-full w-full rounded-xl border bg-ground p-4 text-left transition-colors",
                    selected === s.id ? "border-primary/50 bg-primary-wash" : "border-hairline hover:bg-surface",
                  )}>
                  <div className="mb-2 flex items-center justify-between gap-2"><span className="font-data text-[10px] text-ink-faint">STAGE {String(i + 1).padStart(2, "0")}</span><span className="text-[10px] text-primary-deep">Inspect</span></div>
                  <div className="journey-node-title"><span className="journey-node-icon"><Icon aria-hidden size={19} /></span><div><span className="text-sm font-semibold tracking-tight text-ink">{s.name}</span><p>{STAGE_HINTS[i]}</p></div></div>
                  <div className="mt-0.5 min-h-[16px] font-data text-[10.5px] leading-snug text-ink-faint">
                    <Vital id={s.id} config={config}
                      inventory={inventory.data ?? null}
                      belief={beliefQ.data ?? null} orgCount={orgsQ.data?.total_items ?? null} />
                  </div>
                  <div className="mt-1.5 min-h-[20px]">
                    {traced && (
                      <span data-testid={`verdict-${s.id}`}
                        className={cn("inline-flex max-w-full items-center truncate rounded-full px-2 py-0.5 text-[10.5px] font-medium opacity-0 transition-opacity duration-300", CHIP[v.status], traced && "opacity-100")}
                        style={{ transitionDelay: `${i * 90}ms` }}
                        title={v.because}>
                        {v.text}
                      </span>
                    )}
                  </div>
                </button>
                {i < STAGES.length - 1 && <svg className="journey-connector" viewBox="0 0 32 10" preserveAspectRatio="none" aria-hidden>
                  <path d="M0 5 H32" className="signal-base" /><path d="M0 5 H32" className="signal-packet" />
                  <path d="M25 1 L30 5 L25 9" className="signal-arrow" />
                </svg>}
              </div>
            );
          })}
        </div>
        <div className="journey-legend"><span>Select a stage to open its inspector</span><span>Trace results: passed | warning | stopped | unknown</span></div>
      </section>
      <p className="mt-3 text-[11px] text-ink-faint">
        * The guardrail verdict uses the server's own dry run. It sends your trace message to the
        gateway for policy evaluation, with no provider call. The other stages explain configuration;
        unknown runtime facts remain unknown.
      </p>

      {/* ── the selected stage ── */}
      {selectedMeta && (
        <Dialog open onOpenChange={(open) => { if (!open) setSelected(null); }}>
        <DialogContent data-testid="stage-panel" className="canvas-inspector-drawer">
          <p className="studio-eyebrow mb-5">STAGE INSPECTOR | CONFIGURATION VIEW</p>
          <header className="mb-2 flex flex-wrap items-baseline justify-between gap-2">
            <DialogTitle>{selectedMeta.name}</DialogTitle>
            {selectedMeta.configPath && (
              <Link to={selectedMeta.configPath}
                className="inline-flex items-center gap-1 text-[12.5px] font-medium text-primary underline-offset-2 hover:underline">
                Open {selectedMeta.configLabel} <ArrowRight aria-hidden className="size-3.5" />
              </Link>
            )}
          </header>
          <DialogDescription className="max-w-[78ch] text-[13px] leading-relaxed text-ink-soft">{selectedMeta.story}</DialogDescription>

          <div className="mt-6 rounded-xl border border-hairline bg-surface p-4">
            <p className="text-[10px] uppercase tracking-wider text-ink-faint">Configuration snapshot</p>
            <p className="mt-2 font-data text-sm"><Vital id={selectedMeta.id} config={config}
              inventory={inventory.data ?? null}
              belief={beliefQ.data ?? null} orgCount={orgsQ.data?.total_items ?? null} /></p>
          </div>
          {!traced && <div className="mt-5 rounded-xl border border-dashed border-hairline p-5">
            <Play aria-hidden className="mb-3 size-5 text-primary-deep" />
            <h3 className="text-sm font-medium">No request traced yet</h3>
            <p className="mt-2 text-xs leading-6 text-ink-soft">Close this inspector, describe a request and choose Trace. The configuration explanation and available policy results will appear here. Runtime facts this page cannot verify remain unknown.</p>
          </div>}

          {traced && (
            <div className="mt-3 rounded-(--radius-control) bg-surface px-3.5 py-3">
              <span className={cn("inline-flex items-center rounded-full px-2 py-0.5 text-[10.5px] font-medium", CHIP[verdicts[selectedMeta.id].status])}>
                {verdicts[selectedMeta.id].text}
              </span>
              <p className="mt-1.5 max-w-[78ch] text-[12.5px] leading-relaxed text-ink-soft">
                {verdicts[selectedMeta.id].because}
              </p>
            </div>
          )}

          {selectedMeta.id === "guardrails" && traced && dryRunQ.data && (
            <div className="mt-3">
              <div className="mb-1 text-[11px] text-ink-faint">the chain, in order - the server's own verdicts</div>
              <ul className="space-y-1">
                {dryRunQ.data.rows.map((r) => (
                  <li key={`${r.stage}-${r.name}`}
                    className="flex flex-wrap items-baseline gap-x-2 rounded-(--radius-control) border border-hairline px-3 py-1.5 text-[12px]">
                    <span className="font-data text-ink">{r.name}</span>
                    <span className="text-[10.5px] text-ink-faint">{r.stage} | {r.effective_state}</span>
                    <span className={cn("ml-auto font-medium",
                      r.verdict.startsWith("would block") ? "text-danger"
                        : r.verdict.startsWith("would pass") ? "text-[#0c7a5c]" : "text-ink-soft")}>
                      {r.verdict}
                    </span>
                  </li>
                ))}
              </ul>
            </div>
          )}

          {selectedMeta.id === "route" && traced && sim && (
            <div className="mt-3">
              <div className="mb-1 text-[11px] text-ink-faint">the walkthrough, step by step</div>
              <ol className="space-y-1">
                {sim.steps.map((st) => (
                  <li key={st.stage} className="rounded-(--radius-control) border border-hairline px-3 py-1.5 text-[12px]">
                    <span className="font-medium text-ink">{st.title}:</span>{" "}
                    <span className="text-ink-soft">{st.outcome} {st.because}</span>
                  </li>
                ))}
              </ol>
            </div>
          )}

          {selectedMeta.id === "provider" && (
            <div className="mt-3">
              <div className="mb-1.5 text-[11px] text-ink-faint">
                pull the plug before reality does
              </div>
              <LadderWhatIf providers={[]} models={[]} remote />
            </div>
          )}

          {selectedMeta.id === "limits" && (
            <div className="mt-3">
              <div className="mb-1.5 text-[11px] text-ink-faint">
                which gate closes for a real key, and the refusal its caller would see
              </div>
              <LimitGates orgs={orgs} />
            </div>
          )}
        </DialogContent>
        </Dialog>
      )}
    </div>
  );
}

/** One stage's always-on vital - live numbers where a cheap read exists, never a fabrication. */
function Vital({ id, config, inventory, belief, orgCount }: {
  id: StageId; config: EffectiveConfig | null;
  inventory: RegistrySummary | null;
  belief: { enabled: boolean; version: number | null } | null; orgCount: number | null;
}) {
  switch (id) {
    case "identity": return <>{orgCount == null ? "-" : `${orgCount} org${orgCount === 1 ? "" : "s"}`}</>;
    case "allow": return <>per key</>;
    case "capability": return <>{inventory == null ? "-" : `${inventory.models} registrations`}</>;
    case "limits": return <>org | app | user | key</>;
    case "guardrails": {
      const on = config?.guardrails.find((e) => e.key === "pointsman.guardrails.enabled")?.value;
      return <>{config == null ? "-" : on === false ? "chain off" : "chain on"}</>;
    }
    case "cache": {
      const t = config?.cache.find((e) => e.key === "pointsman.cache.modalities.text.threshold")?.value;
      return <>{typeof t === "number" ? `semantic at ${t}` : "two tiers"}</>;
    }
    case "route": return <>{config == null ? "-" : `${parseGroups(config.routing).length} groups`}</>;
    case "provider": {
      return <>{inventory ? `${inventory.enabledProviders}/${inventory.providers} enabled` : "-"}</>;
    }
    case "learn": return <>{belief == null ? "-" : belief.enabled ? `v${belief.version ?? "-"}` : "bandit off"}</>;
  }
}

function FirstRun({ steps }: { steps: ReturnType<typeof firstRunSteps> }) {
  return (
    <div data-testid="first-run"
      className="mb-4 flex flex-wrap items-center gap-2 rounded-(--radius-card) border border-hairline bg-surface px-4 py-3">
      <span className="mr-1 text-[12.5px] font-medium text-ink">Bring this gateway alive:</span>
      {steps.map((s) => (
        <Link key={s.label} to={s.path}
          className={cn("inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-[11.5px] font-medium transition-colors",
            s.done === true
              ? "border-ok/40 bg-ok/[0.06] text-[#0c7a5c]"
              : "border-hairline bg-ground text-ink-soft hover:border-primary/40 hover:text-primary-deep")}>
          {s.done === true && <Check aria-hidden className="size-3" />}
          {s.label}
        </Link>
      ))}
      <span className="text-[11px] text-ink-faint">each step lights its stage below</span>
    </div>
  );
}
