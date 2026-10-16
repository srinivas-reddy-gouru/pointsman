import GroupBuilder from "@/pages/control/GroupBuilder";
import { ControlWorkspaces } from "@/components/control/ControlWorkspaces";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  AlertTriangle, Archive, BookOpen, ChevronDown, ChevronRight, CircleHelp, Play, TrainFront,
} from "lucide-react";
import { Link, useSearchParams } from "react-router-dom";
import { Button } from "@/components/ui/button";
import RehearseTab from "@/pages/control/RehearseTab";
import { control, type ConfigEntry, type GroupValue } from "@/lib/control";
import { ConfigCard, ConfigRow } from "@/components/control/ConfigEntry";
import { cn } from "@/lib/utils";
import {
  FALLBACK_RUNGS, GLOSSARY, SEED_ONLY_KEYS, STAGES, STRATEGIES, STRATEGY_KIND_COPY,
  WHAT_IS_ROUTING, type StrategyDoc,
} from "@/pages/control/routingCopy";
import {
  parseGroups, probeableHeaders, simulate, type SimRequest, type SimStep,
} from "@/pages/control/routeSim";
import { EXTERNAL_STRATEGIES, TASK_TYPES, canonicalStrategy } from "@/pages/control/strategyCatalog";
import { RouteFlow } from "@/pages/control/RouteFlow";

/**
 * Control > Routing.
 *
 * <p><b>Second pass, after review.</b> The first rebuild turned a config dump into a four-stage
 * walkthrough, which was the right shape and the wrong voice: it still said "deployments",
 * "candidates" and "operator refresh" to a reader who had come to find out what routing IS. Two
 * things came out of that review and both are structural, not cosmetic.
 *
 * <p><b>One: the page held two different things pretending to be one.</b> There is the FLOW - what
 * happens to a request, which is a thing you learn once - and there is the CONFIG - the current
 * values, which is a thing you check. A newcomer needs the first and is confused by the second; an
 * operator wants the second and is slowed by the first. They are now two tabs, and neither is a
 * worse version of the other.
 *
 * <p><b>Two: reading is a poor way to learn a decision procedure.</b> So the flow tab leads with a
 * walkthrough you drive: name a model, set the headers, and watch which group takes it, which rule
 * picks, and what happens if that fails - computed from the configuration actually loaded. It is
 * honest about its limits by construction (see {@link simulate}): conditions it cannot evaluate say
 * so, and strategies that read live measurements name the rule rather than inventing a winner. The
 * label says it traces configuration and sends nothing, because a walkthrough that reads like a
 * live trace is a lie a newcomer cannot catch.
 *
 * <p>The page is still entirely read-only, for the unchanged reason: routing config is
 * boot/refreshable, so an edit control here would be a control that lies.
 */
export default function ControlRouting() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  // ?tab=rehearse deep-links a view, same philosophy as the canvas's shareable probe: state
  // worth sending a colleague is state a URL can carry. Params seed only; clicking still rules.
  const [params] = useSearchParams();
  const [tab, setTab] = useState<"flow" | "config" | "rehearse" | "groups">(() => {
    const t = params.get("tab");
    return t === "config" || t === "rehearse" || t === "groups" ? t : "flow";
  });

  if (q.isError) return <QueryProblem title="Could not load routing" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading routing..." />;
  const entries = q.data.routing;

  return (
    <div className="mx-auto max-w-[1380px] space-y-5">
      <ControlWorkspaces active="routing" />
      <header>
        <PageTitle page="routing" className="text-2xl font-semibold tracking-tight text-ink">Routing</PageTitle>
        <p className="mt-1 max-w-[70ch] text-sm text-ink-soft">{WHAT_IS_ROUTING.lead}</p>
        <Button asChild variant="outline" size="sm" className="mt-3"><Link to="/control/studio?area=routing">Explore configuration drafts</Link></Button>
      </header>

      <div role="tablist" aria-label="Routing views" className="flex gap-1 border-b border-hairline">
        <TabButton active={tab === "flow"} onClick={() => setTab("flow")} id="routing-tab-flow">
          How it works
        </TabButton>
        <TabButton active={tab === "config"} onClick={() => setTab("config")} id="routing-tab-config">
          Current settings
        </TabButton>
        <TabButton active={tab === "rehearse"} onClick={() => setTab("rehearse")} id="routing-tab-rehearse">
          Try a change
        </TabButton>
        <TabButton active={tab === "groups"} onClick={() => setTab("groups")} id="routing-tab-groups">Create group</TabButton>
      </div>

      {tab === "groups" ? <GroupBuilder entries={entries} /> : tab === "flow" ? <FlowTab entries={entries} />
        : tab === "config" ? <ConfigTab entries={entries} />
        : <RehearseTab entries={entries} />}
    </div>
  );
}

function TabButton({ active, onClick, id, children }: {
  active: boolean; onClick: () => void; id: string; children: React.ReactNode;
}) {
  return (
    <button type="button" role="tab" id={id} aria-selected={active} onClick={onClick}
      className={cn("-mb-px border-b-2 px-3.5 py-2 text-[13px] font-medium transition-colors",
        active ? "border-primary text-ink" : "border-transparent text-ink-soft hover:text-ink")}>
      {children}
    </button>
  );
}

/* ── the flow tab: learn it once ──────────────────────────────────────────── */

function FlowTab({ entries }: { entries: ConfigEntry[] }) {
  return (
    <div className="space-y-5">
      <Walkthrough entries={entries} />
      <Primer />

      <div>
        <h2 className="text-[15px] font-semibold text-ink">The four stages, one by one</h2>
        <p className="mt-0.5 text-[12.5px] text-ink-soft">
          Every request goes through these in order, whether or not you have configured anything.
        </p>
      </div>

      {STAGES.map((stage) => (
        <section key={stage.n} data-testid={`routing-stage-${stage.n}`}
          className="overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
          <header className="flex items-start gap-3 px-4 py-3.5">
            <span aria-hidden
              className="mt-0.5 flex size-6 flex-none items-center justify-center rounded-full bg-primary-wash text-[12px] font-semibold text-primary-deep">
              {stage.n}
            </span>
            <div className="min-w-0">
              <h3 className="text-[15px] font-semibold text-ink">{stage.title}</h3>
              <p className="mt-0.5 text-[12.5px] font-medium text-ink-soft">{stage.question}</p>
              <p className="mt-1.5 max-w-[68ch] text-[12.5px] leading-relaxed text-ink-soft">{stage.body}</p>
            </div>
          </header>
          {stage.n === 3 && <StrategyList entries={entries} />}
          {stage.n === 4 && <LadderBlock />}
        </section>
      ))}

      <Glossary />
    </div>
  );
}

/** The "what even is this" card. Leads the flow tab because it is the first question. */
function Primer() {
  return (
    <section data-testid="routing-primer"
      className="rounded-(--radius-card) border border-hairline bg-surface/60 px-4 py-4">
      <div className="flex items-start gap-3">
        <TrainFront aria-hidden className="mt-0.5 size-5 flex-none text-primary-deep" />
        <div className="min-w-0 space-y-2">
          <p className="max-w-[70ch] text-[13px] leading-relaxed text-ink-soft">{WHAT_IS_ROUTING.body}</p>
          <p className="max-w-[70ch] text-[13px] leading-relaxed text-ink-soft">{WHAT_IS_ROUTING.why}</p>
        </div>
      </div>
    </section>
  );
}

/* ── the walkthrough: learn it by driving it ──────────────────────────────── */

function Walkthrough({ entries }: { entries: ConfigEntry[] }) {
  const groups = useMemo(() => parseGroups(entries), [entries]);
  const probes = useMemo(() => probeableHeaders(groups), [groups]);
  const models = useMemo(() => {
    const set = new Set<string>();
    for (const g of groups) for (const c of g.value.candidates) set.add(c.model);
    return [...set].sort();
  }, [groups]);

  // Open on a group: it is the branch with a choice in it, so the diagram has something
  // to show on first paint rather than a straight line down the plain-model side.
  const [model, setModel] = useState(groups[0]?.name ?? models[0] ?? "gpt-4o");
  const [on, setOn] = useState<Record<string, boolean>>({});
  const [ran, setRan] = useState(false);
  const [selected, setSelected] = useState(1);
  // Only meaningful when a group asks an outside classifier: the real strategy checks the tenant's
  // opt-in before any hint, and this page cannot see who the tenant is. Unknown by default, so the
  // walkthrough previews conditionally instead of naming a winner it cannot know.
  const usesExternal = useMemo(() => groups.some((g) => g.value.strategy != null && EXTERNAL_STRATEGIES.has(canonicalStrategy(g.value.strategy))), [groups]);
  const [eligibility, setEligibility] = useState<NonNullable<SimRequest["tenantEligibility"]>>("unknown");
  // A task hint is a header the caller sends (X-Task-Type); the header toggles below are derived
  // from `when:` conditions, which need not mention it, so an external-classifier group gets its
  // own way of saying "with this hint". "" = no hint.
  const [taskHintValue, setTaskHintValue] = useState("");

  const headers = useMemo(
    () => ({
      ...Object.fromEntries(probes.filter((p) => on[`${p.header}=${p.equals}`])
        .map((p) => [p.header, p.equals])),
      ...(usesExternal && taskHintValue !== "" ? { "X-Task-Type": taskHintValue } : {}),
    }),
    [probes, on, usesExternal, taskHintValue]);
  // The walkthrough re-runs on the request, not on the object identity: `headers` is rebuilt on
  // every toggle, so it is keyed by its content. Hoisted out of the dependency array because an
  // expression in there cannot be checked statically, and the array had also lost `req`.
  const headerKey = JSON.stringify(headers);
  const result = useMemo(
    () => simulate(entries, { model, headers, tenantEligibility: eligibility }),
    // eslint-disable-next-line react-hooks/exhaustive-deps -- headerKey stands in for headers
    [entries, model, headerKey, eligibility]);

  return (
    <section data-testid="routing-walkthrough"
      className="routing-lab overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
      <header className="border-b border-hairline px-4 py-3.5">
        <h2 className="flex items-center gap-2 text-[15px] font-semibold text-ink">
          <Play aria-hidden className="size-4 text-primary-deep" />
          Try it: build a request and see where it goes
        </h2>
        <p className="mt-1 max-w-[70ch] text-[12.5px] leading-relaxed text-ink-soft">
          Ask for a group or a single model, switch on a header, then select any node to see what
          happens there. The route your request takes is drawn on the chart.{" "}
          <b className="font-medium text-ink">Nothing is sent</b> - this reads the settings on this
          page and explains them. No request reaches a provider and nothing is charged.
        </p>
      </header>

      <div className="flex flex-wrap items-end gap-4 border-b border-hairline bg-surface/40 px-4 py-3.5">
        <label className="flex flex-col gap-1">
          <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
            The caller asks for
          </span>
          <select value={model} onChange={(e) => { setModel(e.target.value); setRan(true); setSelected(1); }}
            data-testid="sim-model"
            className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
            {/* Groups and models are listed apart because asking for one is not the same act as
                asking for the other - which is the first fork in the diagram, and the thing the
                old flat list hid. */}
            {groups.length > 0 && (
              <optgroup label="Groups - a shortlist you named">
                {groups.map((g) => <option key={g.name} value={g.name}>{g.name}</option>)}
              </optgroup>
            )}
            <optgroup label="Individual models">
              {models.map((m) => <option key={m} value={m}>{m}</option>)}
            </optgroup>
            <optgroup label="Awkward cases">
              <option value="a-model-nobody-registered">a name nobody registered</option>
              <option value="">(no model named at all)</option>
            </optgroup>
          </select>
        </label>

        {usesExternal && (
          <label className="flex flex-col gap-1">
            <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
              tenant opted in to Jev?
            </span>
            <select value={eligibility} data-testid="sim-tenant-eligibility"
              onChange={(e) => { setEligibility(e.target.value as NonNullable<SimRequest["tenantEligibility"]>); setRan(true); setSelected(1); }}
              className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
              <option value="unknown">not known here</option>
              <option value="allowed">yes - on the allowlist</option>
              <option value="denied">no - not opted in</option>
            </select>
          </label>
        )}

        {usesExternal && (
          <label className="flex flex-col gap-1">
            <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
              with a task hint (X-Task-Type)
            </span>
            <select value={taskHintValue} data-testid="sim-task-hint"
              onChange={(e) => { setTaskHintValue(e.target.value); setRan(true); setSelected(1); }}
              className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
              <option value="">none - the classifier would be asked</option>
              {TASK_TYPES.map((t) => <option key={t} value={t}>{t}</option>)}
            </select>
          </label>
        )}

        {probes.length > 0 && (
          <div className="flex flex-col gap-1">
            <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
              and sends these headers
            </span>
            <div className="flex flex-wrap gap-1.5">
              {probes.map((p) => {
                const key = `${p.header}=${p.equals}`;
                const active = !!on[key];
                return (
                  <button key={key} type="button" data-testid={`sim-header-${p.header}`}
                    aria-pressed={active}
                    onClick={() => { setOn((s) => ({ ...s, [key]: !s[key] })); setRan(true); setSelected(1); }}
                    className={cn("rounded-full border px-2.5 py-1 font-data text-[11.5px] transition-colors",
                      active ? "border-primary bg-primary-wash text-primary-deep"
                             : "border-hairline bg-ground text-ink-soft hover:text-ink")}>
                    {p.header}: {p.equals}
                  </button>
                );
              })}
            </div>
          </div>
        )}
      </div>

      <RouteFlow steps={result.steps} path={result.path} selected={selected} onSelect={setSelected} />

      {/*
        The same trace as a linear list. Kept, not replaced: the diagram is faster to read but it
        shows one stage at a time, and someone comparing all four - or reading with a screen reader,
        or copying the reasoning into a ticket - wants it laid out at once.
      */}
      <details className="border-t border-hairline">
        <summary className="cursor-pointer px-4 py-2.5 text-[12px] font-medium text-primary-deep hover:underline">
          Read all {result.steps.length} step{result.steps.length === 1 ? "" : "s"} as a list
        </summary>
        <ol data-testid="sim-steps" className="divide-y divide-hairline border-t border-hairline">
          {result.steps.map((step) => <SimStepRow key={step.stage} step={step} />)}
        </ol>
      </details>

      {!ran && (
        <p className="border-t border-hairline px-4 py-2.5 text-[11.5px] text-ink-faint">
          Hover a step to see what happens there. Change the model or a header above and the whole
          path re-runs.
        </p>
      )}
    </section>
  );
}

const STATUS_STYLE: Record<SimStep["status"], { dot: string; label: string | null }> = {
  ok: { dot: "bg-ok", label: null },
  warn: { dot: "bg-warn", label: "worth knowing" },
  stop: { dot: "bg-danger", label: "stops here" },
  unknown: { dot: "bg-ink-faint", label: "depends on live conditions" },
};

function SimStepRow({ step }: { step: SimStep }) {
  const s = STATUS_STYLE[step.status];
  return (
    <li className="px-4 py-3">
      <div className="flex items-start gap-2.5">
        <span aria-hidden className={cn("mt-1.5 size-2 flex-none rounded-full", s.dot)} />
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-baseline gap-x-2">
            <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
              Step {step.stage}
            </span>
            <span className="text-[12px] text-ink-faint">{step.title}</span>
            {s.label && (
              <span className={cn("rounded-full px-1.5 py-0.5 text-[10px] font-medium",
                step.status === "stop" ? "bg-danger/10 text-danger"
                  : step.status === "warn" ? "bg-warn/12 text-[#9a6516]"
                  : "bg-surface text-ink-soft")}>
                {s.label}
              </span>
            )}
          </div>
          <p className="mt-0.5 max-w-[68ch] text-[13px] font-medium leading-relaxed text-ink">{step.outcome}</p>
          <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">{step.because}</p>

          {step.detail && step.detail.length > 0 && (
            <ul className="mt-1.5 space-y-0.5">
              {step.detail.map((d) => (
                <li key={d.label} className="flex flex-wrap items-baseline gap-x-1.5 text-[11.5px]">
                  <span className={cn("font-data", d.picked ? "font-medium text-ink" : "text-ink-soft")}>
                    {d.label}
                  </span>
                  <span className="text-ink-faint">{d.note}</span>
                  {d.picked && (
                    <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
                      takes it
                    </span>
                  )}
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>
    </li>
  );
}

/* ── stage 3's list of rules ──────────────────────────────────────────────── */

function StrategyList({ entries }: { entries: ConfigEntry[] }) {
  const [open, setOpen] = useState(false);
  const active = String(entries.find((e) => e.key === "pointsman.routing.default-strategy")?.value
    ?? "weighted-random");
  const doc = STRATEGIES.find((s) => s.name === active);
  return (
    <div className="border-t border-hairline px-4 py-3.5">
      <div className="flex flex-wrap items-baseline gap-2">
        <span className="text-[12.5px] text-ink-soft">Right now the default rule is</span>
        <span className="font-data text-[13px] font-semibold text-ink">{active}</span>
      </div>
      {doc
        ? <p className="mt-1 max-w-[68ch] text-[12.5px] leading-relaxed text-ink-soft">{doc.summary}</p>
        : (
          <p data-testid="routing-unknown-strategy"
            className="mt-1 flex max-w-[68ch] items-start gap-1.5 text-[12.5px] leading-relaxed text-[#9a6516]">
            <AlertTriangle aria-hidden className="mt-0.5 size-3.5 flex-none" />
            <span>
              That is not a rule Pointsman has. It quietly uses its own default instead of failing,
              so requests are still being answered - just not by the rule written down here. Check
              the spelling against the list below.
            </span>
          </p>
        )}

      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="mt-2.5 inline-flex items-center gap-1 text-[12px] font-medium text-primary-deep hover:underline">
        {open ? <ChevronDown aria-hidden className="size-3.5" /> : <ChevronRight aria-hidden className="size-3.5" />}
        See all {STRATEGIES.length} rules and when you would use each
      </button>

      {open && (
        <ul className="mt-2 space-y-1.5">
          {STRATEGIES.map((s) => <StrategyRow key={s.name} doc={s} active={s.name === active} />)}
        </ul>
      )}
    </div>
  );
}

function StrategyRow({ doc, active }: { doc: StrategyDoc; active: boolean }) {
  return (
    <li className={cn("rounded-(--radius-control) border px-3 py-2",
      active ? "border-primary/40 bg-primary-wash/40" : "border-hairline bg-surface/50")}>
      <div className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
        <span className="font-data text-[12.5px] font-medium text-ink">{doc.name}</span>
        <span className="rounded-full bg-ground px-1.5 py-0.5 text-[10px] font-medium text-ink-faint"
          title={STRATEGY_KIND_COPY[doc.kind]}>
          {doc.kind}
        </span>
        {active && (
          <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
            in use now
          </span>
        )}
      </div>
      <p className="mt-0.5 text-[12px] leading-relaxed text-ink-soft">{doc.summary}</p>
      <p className="mt-0.5 text-[11.5px] leading-relaxed text-ink-faint">{doc.useWhen}</p>
    </li>
  );
}

function LadderBlock() {
  return (
    <div className="border-t border-hairline px-4 py-3.5">
      <div className="mb-2 text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
        What it tries, in order, until something answers
      </div>
      <ol className="space-y-1.5">
        {FALLBACK_RUNGS.map((rung, i) => (
          <li key={rung.label} className="flex gap-2.5">
            <span aria-hidden
              className="mt-0.5 flex size-4 flex-none items-center justify-center rounded-full bg-surface text-[10px] font-semibold text-ink-faint">
              {i + 1}
            </span>
            <div className="min-w-0">
              <span className="text-[12.5px] font-medium text-ink">{rung.label}</span>
              <p className="text-[11.5px] leading-relaxed text-ink-faint">{rung.detail}</p>
            </div>
          </li>
        ))}
      </ol>
      <p className="mt-2.5 max-w-[68ch] text-[11.5px] leading-relaxed text-ink-faint">
        A step you have not set anything up for is skipped, not failed. And a backup you named
        yourself changes the ORDER things are tried in - it can never let through a model your
        rules would otherwise have refused.
      </p>
    </div>
  );
}

function Glossary() {
  const [open, setOpen] = useState(false);
  return (
    <section data-testid="routing-glossary" className="rounded-(--radius-card) border border-hairline bg-surface/50">
      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="flex w-full items-center gap-2.5 px-4 py-3 text-left">
        <BookOpen aria-hidden className="size-4 flex-none text-ink-faint" />
        <span className="flex-1 text-[13px] font-medium text-ink">The words on this page, defined</span>
        {open ? <ChevronDown aria-hidden className="size-4 flex-none text-ink-faint" />
              : <ChevronRight aria-hidden className="size-4 flex-none text-ink-faint" />}
      </button>
      {open && (
        <dl className="space-y-2 border-t border-hairline px-4 py-3">
          {GLOSSARY.map((g) => (
            <div key={g.term}>
              <dt className="text-[12.5px] font-medium text-ink">{g.term}</dt>
              <dd className="max-w-[70ch] text-[12px] leading-relaxed text-ink-soft">{g.means}</dd>
            </div>
          ))}
        </dl>
      )}
    </section>
  );
}

/* ── the config tab: check a value ────────────────────────────────────────── */

function ConfigTab({ entries }: { entries: ConfigEntry[] }) {
  const groups = entries.filter((e) => e.key.startsWith("pointsman.routing.groups."));
  const seedOnly = entries.filter((e) => SEED_ONLY_KEYS.has(e.key));
  const byKey = new Map(entries.map((e) => [e.key, e]));

  const claimed = new Set(STAGES.flatMap((s) => s.keys));
  const unclaimed = entries.filter(
    (e) => !claimed.has(e.key)
      && !e.key.startsWith("pointsman.routing.groups.")
      && !SEED_ONLY_KEYS.has(e.key));

  return (
    <div className="space-y-5">
      <section className="flex items-start gap-3 rounded-(--radius-card) border border-hairline bg-surface/60 px-4 py-3.5">
        <CircleHelp aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />
        <div className="min-w-0 space-y-1.5">
          <p className="max-w-[70ch] text-[12.5px] leading-relaxed text-ink-soft">
            <b className="font-medium text-ink">Nothing here can be edited, and that is deliberate.</b>{" "}
            These settings are read when the gateway starts up, from its configuration file - not
            from a database. A text box on this page could accept your change and the running
            gateway would carry on ignoring it, which is worse than having no text box.
          </p>
          <p className="max-w-[70ch] text-[12.5px] leading-relaxed text-ink-soft">
            The badge on each row tells you what it would take to change it.{" "}
            <b className="font-medium text-ink">set in gateway config</b> means editing the file and
            restarting. <b className="font-medium text-ink">refreshable</b> means it can be reloaded
            without a restart. <b className="font-medium text-ink">live</b> means it can be changed
            on a running gateway.
          </p>
          <p className="max-w-[70ch] text-[12.5px] leading-relaxed text-ink-soft">
            The models inside a group ARE editable, because those live in the database - you will
            find them under Connect.
          </p>
        </div>
      </section>

      <GroupsBlock groups={groups} />

      {STAGES.map((stage) => {
        const rows = stage.keys.map((k) => byKey.get(k)).filter((e): e is ConfigEntry => !!e);
        if (rows.length === 0) return null;
        return (
          <ConfigCard key={stage.n} title={`${stage.n}. ${stage.title}`} entries={rows} />
        );
      })}

      {unclaimed.length > 0 && <ConfigCard title="Other routing settings" entries={unclaimed} />}

      <SeedOnlyDisclosure entries={seedOnly} />
    </div>
  );
}

function GroupsBlock({ groups }: { groups: ConfigEntry[] }) {
  if (groups.length === 0) {
    return (
      <section data-testid="routing-no-groups"
        className="rounded-(--radius-card) border border-hairline bg-ground px-4 py-4 shadow-(--shadow-card)">
        <h2 className="text-[15px] font-semibold text-ink">Groups</h2>
        <p className="mt-1 max-w-[68ch] text-[12.5px] leading-relaxed text-ink-soft">
          <b className="font-medium text-ink">None are set up.</b> Every request goes to exactly the
          model it names, so there is never a shortlist and the choosing rule never gets used. Adding
          a group is how you give Pointsman something to choose between.
        </p>
      </section>
    );
  }
  return (
    <section className="rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
      <header className="border-b border-hairline px-4 py-3">
        <h2 className="text-[15px] font-semibold text-ink">
          Groups ({groups.length})
        </h2>
        <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">
          Checked in the order shown. The first one whose condition fits takes the request.
        </p>
      </header>
      <div className="space-y-2.5 px-4 py-3.5">
        {groups.map((g) => <GroupCard key={g.key} entry={g} />)}
      </div>
    </section>
  );
}

function GroupCard({ entry }: { entry: ConfigEntry }) {
  const g = entry.value as GroupValue;
  const name = entry.key.replace("pointsman.routing.groups.", "");
  const weighted = g.candidates.filter((c) => c.weight != null);
  const total = weighted.reduce((sum, c) => sum + (c.weight ?? 0), 0);
  // Only weighted-random consumes weights. A share bar under round-robin would be a picture of a
  // rule that is not running.
  const weightsApply = g.strategy == null || g.strategy === "weighted-random";

  return (
    <div data-testid={`routing-group-${name}`}
      className="rounded-(--radius-control) border border-hairline bg-surface/60 px-3.5 py-3">
      <div className="flex flex-wrap items-baseline gap-x-2.5 gap-y-1">
        <span className="font-data text-[13px] font-medium text-ink">{name}</span>
        <span className="rounded-full bg-ground px-2 py-0.5 font-data text-[11px] text-ink-soft">
          {g.strategy ?? "uses the default rule"}
        </span>
        {g.learned_weights && (
          <span className="rounded-full bg-primary-wash px-2 py-0.5 text-[10.5px] font-medium text-primary-deep"
            title="The shares below are adjusted by what the router has learned, rather than being fixed.">
            learned shares
          </span>
        )}
        {g.objective && (
          <span data-testid={`routing-objective-${name}`}
            className="rounded-full bg-[#e6f4ef] px-2 py-0.5 text-[10.5px] font-medium text-ok">
            optimises: {g.objective === "cost" ? "lowest observed cost" : "balanced reward"}
          </span>
        )}
      </div>
      {g.description && <p className="mt-1 text-[12px] text-ink-soft">{g.description}</p>}
      {g.objective === "cost" && (
        <p className="mt-1 text-[11.5px] leading-relaxed text-ink-faint">
          Picks the member with the lowest sampled cost per completed call, learned from real usage and started from
          declared prices. It learns inside the gateway, so its responses carry no decision id and no rating attaches.
        </p>
      )}

      <p className="mt-2 text-[11.5px] text-ink-faint">
        {g.when
          ? <>Used when <code className="font-data text-ink-soft">{g.when}</code></>
          : <>Used for every request that gets this far.</>}
      </p>

      <div className="mt-2 space-y-1">
        {g.candidates.map((c) => {
          const share = weightsApply && total > 0 && c.weight != null
            ? Math.round((c.weight / total) * 100) : null;
          return (
            <div key={`${c.provider}/${c.model}`} className="flex flex-wrap items-center gap-2">
              <span className="w-[200px] flex-none truncate font-data text-[12px] text-ink-soft">
                {c.provider} / {c.model}
              </span>
              {share != null && (
                <>
                  <span className="h-1.5 w-[110px] overflow-hidden rounded-full bg-hairline">
                    <span className="block h-full rounded-full bg-primary" style={{ width: `${share}%` }} />
                  </span>
                  <span className="font-data text-[11px] text-ink-faint">~{share}% of traffic</span>
                </>
              )}
              {share == null && c.weight != null && (
                <span className="font-data text-[11px] text-ink-faint">weight {c.weight}</span>
              )}
            </div>
          );
        })}
      </div>

      {!weightsApply && weighted.length > 0 && (
        <p data-testid="routing-weights-unused"
          className="mt-1.5 flex items-start gap-1.5 text-[11px] leading-relaxed text-[#9a6516]">
          <AlertTriangle aria-hidden className="mt-0.5 size-3 flex-none" />
          <span>
            Shares are written down here, but <b className="font-medium">{g.strategy}</b> ignores
            them - only weighted-random divides traffic by share.
          </span>
        </p>
      )}
    </div>
  );
}

function SeedOnlyDisclosure({ entries }: { entries: ConfigEntry[] }) {
  const [open, setOpen] = useState(false);
  if (entries.length === 0) return null;
  return (
    <section data-testid="routing-seed-only" className="rounded-(--radius-card) border border-hairline bg-surface/50">
      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="flex w-full items-start gap-2.5 px-4 py-3 text-left">
        <Archive aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />
        <div className="min-w-0 flex-1">
          <span className="text-[13px] font-medium text-ink">
            Leftovers from first startup ({entries.length}) - not live routing
          </span>
          <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">
            These filled in an empty registry the very first time the gateway started, and are
            ignored on every request since. Changing them changes nothing about how anything routes
            today. They are here because hiding them entirely would be its own kind of lie.
          </p>
        </div>
        {open ? <ChevronDown aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />
              : <ChevronRight aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />}
      </button>
      {open && <div className="border-t border-hairline">{entries.map((e) => <ConfigRow key={e.key} entry={e} />)}</div>}
    </section>
  );
}
