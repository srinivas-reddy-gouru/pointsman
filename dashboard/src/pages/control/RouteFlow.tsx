import { useId } from "react";
import { CircleDashed } from "lucide-react";
import { cn } from "@/lib/utils";
import type { SimPath, SimStep } from "@/pages/control/routeSim";

/**
 * The routing flow as a real flowchart: boxes for things that happen, diamonds for decisions,
 * labelled branches for the yes/no forks, and the path THIS request took drawn live on top.
 *
 * <p><b>Why a flowchart and not four boxes in a row.</b> The previous version was a straight line,
 * which is a picture of a pipeline - and routing is not a pipeline, it is a set of forks. The two
 * questions a reader actually has are "does asking for a group differ from asking for a model" and
 * "what happens when the call fails", and both are branches. A straight line cannot show either, so
 * it showed neither, and the diagram taught nothing the numbered list had not.
 *
 * <p><b>The path is computed, not inferred.</b> {@link SimPath} comes out of the simulation as
 * structured booleans. An earlier instinct was to have the diagram work out its own highlighting by
 * matching the explanation text, which would have drifted from the prose the first time a sentence
 * was reworded. The diagram and the words read the same source.
 *
 * <p><b>What the geometry is faithful to.</b> Every node corresponds to something in the gateway,
 * checked against the code rather than assumed:
 * <ul>
 *   <li>The group fork is {@code CandidateResolver.resolveInternal}: {@code groups().get(requestedModel)}
 *       - a group is resolved BY THE NAME ASKED FOR, so "is that name a group" is genuinely the
 *       first fork and asking for a plain model never consults one.</li>
 *   <li>The condition fork is the {@code when:} gate inside the same method, which returns empty on
 *       a miss - so a failed condition falls through to the plain path rather than failing.</li>
 *   <li>The single-model box is {@code ModelRouter.concreteRoute}: the registry snapshot NAMES the
 *       provider, and the strategy for that path is {@code priority}.</li>
 *   <li>The failure loop is {@link FALLBACK} - the ladder re-derives per hop and feeds back into
 *       the call, which is why it is drawn as a loop and not a terminal box.</li>
 * </ul>
 */

/* ── geometry ─────────────────────────────────────────────────────────────── */

const W = 660;
const H = 470;

/** Node ids are stable and are what the hover panel keys off. */
type NodeId = "start" | "isGroup" | "cond" | "shortlist" | "pick" | "single" | "call"
  | "answered" | "fallback" | "done" | "rejected";

interface Node {
  id: NodeId;
  kind: "terminus" | "process" | "decision";
  x: number; y: number; w: number; h: number;
  label: string;
  /** Which walkthrough step explains this node, when one does. */
  stage?: number;
}

const NODES: Node[] = [
  { id: "start",     kind: "terminus", x: 246, y: 8,   w: 168, h: 34, label: "A request arrives" },
  { id: "isGroup",   kind: "decision", x: 236, y: 62,  w: 188, h: 54, label: "Is that name a group?", stage: 1 },
  { id: "cond",      kind: "decision", x: 60,  y: 146, w: 176, h: 54, label: "Does its condition fit?", stage: 2 },
  { id: "shortlist", kind: "process",  x: 62,  y: 226, w: 172, h: 42, label: "A shortlist of models", stage: 2 },
  { id: "pick",      kind: "process",  x: 62,  y: 288, w: 172, h: 42, label: "One is picked by a rule", stage: 3 },
  { id: "single",    kind: "process",  x: 430, y: 152, w: 190, h: 56, label: "Just that one model,\\nfrom the provider that has it", stage: 2 },
  { id: "call",      kind: "process",  x: 268, y: 350, w: 152, h: 38, label: "Ask the model" },
  { id: "answered",  kind: "decision", x: 262, y: 402, w: 164, h: 52, label: "Did it answer?" },
  { id: "fallback",  kind: "process",  x: 458, y: 402, w: 176, h: 52, label: "Try the next best thing", stage: 4 },
  { id: "done",      kind: "terminus", x: 40,  y: 410, w: 152, h: 36, label: "An answer comes back" },
  { id: "rejected",  kind: "terminus", x: 30,  y: 71,  w: 150, h: 36, label: "Turned away" },
];

const NODE = Object.fromEntries(NODES.map((n) => [n.id, n])) as Record<NodeId, Node>;

interface Edge {
  from: NodeId; to: NodeId;
  d: string;
  label?: string;
  /** Where the branch label sits. */
  lx?: number; ly?: number;
}

const cx = (n: Node) => n.x + n.w / 2;
const bottom = (n: Node) => n.y + n.h;

const EDGES: Edge[] = [
  { from: "start", to: "isGroup", d: `M${cx(NODE.start)},${bottom(NODE.start)} L${cx(NODE.isGroup)},${NODE.isGroup.y}` },
  // yes: left, into the condition check
  { from: "isGroup", to: "cond", label: "yes", lx: 158, ly: 132,
    d: `M${NODE.isGroup.x},${NODE.isGroup.y + NODE.isGroup.h / 2} L${cx(NODE.cond)},${NODE.isGroup.y + NODE.isGroup.h / 2} L${cx(NODE.cond)},${NODE.cond.y}` },
  // no: right, straight to the single model
  { from: "isGroup", to: "single", label: "no", lx: 440, ly: 82,
    d: `M${NODE.isGroup.x + NODE.isGroup.w},${NODE.isGroup.y + NODE.isGroup.h / 2} L${cx(NODE.single)},${NODE.isGroup.y + NODE.isGroup.h / 2} L${cx(NODE.single)},${NODE.single.y}` },
  { from: "cond", to: "shortlist", label: "yes", lx: 156, ly: 216,
    d: `M${cx(NODE.cond)},${bottom(NODE.cond)} L${cx(NODE.shortlist)},${NODE.shortlist.y}` },
  // condition misses: rejoin the plain path
  { from: "cond", to: "single", label: "no", lx: 300, ly: 166,
    d: `M${NODE.cond.x + NODE.cond.w},${NODE.cond.y + NODE.cond.h / 2} L${NODE.single.x},${NODE.cond.y + NODE.cond.h / 2}` },
  { from: "shortlist", to: "pick", d: `M${cx(NODE.shortlist)},${bottom(NODE.shortlist)} L${cx(NODE.pick)},${NODE.pick.y}` },
  { from: "pick", to: "call", d: `M${cx(NODE.pick)},${bottom(NODE.pick)} L${cx(NODE.pick)},${NODE.call.y + 19} L${NODE.call.x},${NODE.call.y + 19}` },
  { from: "single", to: "call", d: `M${cx(NODE.single)},${bottom(NODE.single)} L${cx(NODE.single)},${NODE.call.y + 19} L${NODE.call.x + NODE.call.w},${NODE.call.y + 19}` },
  { from: "call", to: "answered", d: `M${cx(NODE.call)},${bottom(NODE.call)} L${cx(NODE.answered)},${NODE.answered.y}` },
  { from: "answered", to: "done", label: "yes", lx: 208, ly: 420,
    d: `M${NODE.answered.x},${NODE.answered.y + NODE.answered.h / 2} L${NODE.done.x + NODE.done.w},${NODE.done.y + 18}` },
  { from: "answered", to: "fallback", label: "no", lx: 436, ly: 420,
    d: `M${NODE.answered.x + NODE.answered.w},${NODE.answered.y + NODE.answered.h / 2} L${NODE.fallback.x},${NODE.fallback.y + 26}` },
  // the loop back into the call - the ladder re-derives and tries again
  { from: "fallback", to: "call", d: `M${cx(NODE.fallback)},${NODE.fallback.y} L${cx(NODE.fallback)},${NODE.call.y - 14} L${NODE.call.x + NODE.call.w - 24},${NODE.call.y - 14} L${NODE.call.x + NODE.call.w - 24},${NODE.call.y}` },
];

/** The path a rejected request takes: it never gets past the first fork. */
const REJECT_EDGE: Edge = {
  from: "isGroup", to: "rejected", label: "unknown name", lx: 208, ly: 78,
  d: `M${NODE.isGroup.x},${NODE.isGroup.y + NODE.isGroup.h / 2} L${NODE.rejected.x + NODE.rejected.w},${NODE.rejected.y + NODE.rejected.h / 2}`,
};

/* ── which nodes and edges this request actually touched ──────────────────── */

function livePath(path: SimPath): { nodes: Set<NodeId>; edges: Set<string> } {
  const nodes = new Set<NodeId>(["start", "isGroup"]);
  const edges = new Set<string>(["start>isGroup"]);
  const add = (n: NodeId, e?: string) => { nodes.add(n); if (e) edges.add(e); };

  if (path.rejected) {
    add("rejected");
    return { nodes, edges };
  }

  if (path.askedForGroup) {
    add("cond", "isGroup>cond");
    if (path.conditionFits === true) {
      add("shortlist", "cond>shortlist");
      add("pick", "shortlist>pick");
      add("call", "pick>call");
    } else if (path.conditionFits === false) {
      add("single", "cond>single");
      add("call", "single>call");
    } else {
      // Cannot be checked here: BOTH onward branches stay lit, because either is possible and
      // dimming one would be a claim this page has no basis for.
      add("shortlist", "cond>shortlist");
      add("pick", "shortlist>pick");
      add("single", "cond>single");
      add("call", "pick>call");
      edges.add("single>call");
    }
  } else {
    add("single", "isGroup>single");
    add("call", "single>call");
  }

  add("answered", "call>answered");
  add("done", "answered>done");
  return { nodes, edges };
}

/* ── the component ────────────────────────────────────────────────────────── */

export function RouteFlow({ steps, path, selected, onSelect }: {
  steps: SimStep[];
  path: SimPath;
  selected: number;
  onSelect: (stage: number) => void;
}) {
  const arrowId = useId();
  const arrowLiveId = useId();
  const byStage = new Map(steps.map((s) => [s.stage, s]));
  const live = livePath(path);
  const active = byStage.get(selected) ?? null;

  const shown = NODES.filter((n) => n.id !== (path.rejected ? "done" : "rejected"));

  return (
    <div data-testid="route-flow">
      <div className="overflow-x-auto px-3 py-3">
        <svg viewBox={`0 0 ${W} ${H}`} width="100%" style={{ minWidth: 560, maxHeight: 470 }}
          role="img" aria-label="How a request is routed, with this request's path highlighted">
          <defs>
            <marker id={arrowId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="5" markerHeight="5"
              orient="auto-start-reverse">
              <path d="M0,0 L10,5 L0,10 z" fill="var(--color-hairline)" />
            </marker>
            <marker id={arrowLiveId} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="5" markerHeight="5"
              orient="auto-start-reverse">
              <path d="M0,0 L10,5 L0,10 z" fill="var(--color-primary)" />
            </marker>
          </defs>

          {/* edges first, so nodes sit on top of the joins */}
          {[...EDGES, ...(path.rejected ? [REJECT_EDGE] : [])].map((e) => {
            const key = `${e.from}>${e.to}`;
            const on = live.edges.has(key) || (path.rejected && e.to === "rejected");
            return (
              <g key={key}>
                <path d={e.d} fill="none"
                  stroke={on ? "var(--color-primary)" : "var(--color-hairline)"}
                  strokeWidth={on ? 2 : 1.25}
                  opacity={on ? 1 : 0.75}
                  markerEnd={`url(#${on ? arrowLiveId : arrowId})`} />
                {e.label && (
                  <text x={e.lx} y={e.ly} fontSize={10} textAnchor="middle"
                    className="font-data"
                    fill={on ? "var(--color-primary-deep)" : "var(--color-ink-faint)"}
                    fontWeight={on ? 600 : 400}>
                    {e.label}
                  </text>
                )}
              </g>
            );
          })}

          {shown.map((n) => (
            <FlowNode key={n.id} node={n} on={live.nodes.has(n.id)}
              selected={!!n.stage && n.stage === selected}
              step={n.stage ? byStage.get(n.stage) : undefined}
              onSelect={onSelect} />
          ))}
        </svg>
      </div>

      <div id="route-flow-detail" aria-live="polite"
        className="border-t border-hairline bg-surface/40 px-4 py-3.5">
        {active ? <StageDetail step={active} /> : <NotReached stage={selected} />}
      </div>
    </div>
  );
}

function FlowNode({ node, on, selected, step, onSelect }: {
  node: Node; on: boolean; selected: boolean; step?: SimStep; onSelect: (stage: number) => void;
}) {
  const interactive = node.stage != null;
  const tone = !on ? "off" : step?.status === "stop" ? "stop"
    : step?.status === "warn" ? "warn" : node.kind === "terminus" ? "end" : "on";

  const fill = tone === "off" ? "var(--color-ground)"
    : tone === "stop" ? "color-mix(in srgb, var(--color-danger) 9%, white)"
    : tone === "warn" ? "color-mix(in srgb, var(--color-warn) 13%, white)"
    : tone === "end" ? "color-mix(in srgb, var(--color-ok) 10%, white)"
    : "var(--color-primary-wash)";
  const stroke = tone === "off" ? "var(--color-hairline)"
    : tone === "stop" ? "var(--color-danger)"
    : tone === "warn" ? "var(--color-warn)"
    : tone === "end" ? "var(--color-ok)"
    : "var(--color-primary)";

  const { x, y, w, h } = node;
  const shape = node.kind === "decision"
    ? <path d={`M${x + w / 2},${y} L${x + w},${y + h / 2} L${x + w / 2},${y + h} L${x},${y + h / 2} Z`}
        fill={fill} stroke={stroke} strokeWidth={on ? 1.6 : 1} opacity={on ? 1 : 0.65} />
    : <rect x={x} y={y} width={w} height={h} rx={node.kind === "terminus" ? h / 2 : 8}
        fill={fill} stroke={stroke} strokeWidth={on ? 1.6 : 1} opacity={on ? 1 : 0.65} />;

  const lines = node.label.split("\n");
  const text = (
    <text textAnchor="middle" fontSize={node.kind === "decision" ? 10.5 : 11}
      fill={on ? "var(--color-ink)" : "var(--color-ink-faint)"}
      fontWeight={node.kind === "terminus" ? 500 : 600} pointerEvents="none">
      {lines.map((line, i) => (
        <tspan key={line} x={x + w / 2} y={y + h / 2 + 4 - (lines.length - 1) * 6 + i * 12}>{line}</tspan>
      ))}
    </text>
  );

  if (!interactive) return <g>{shape}{text}</g>;

  return (
    <g data-testid={`flow-node-${node.id}`} data-stage={node.stage}
      data-on={on} data-status={step?.status ?? "not-reached"}
      role="button" tabIndex={0} aria-pressed={selected} aria-controls="route-flow-detail"
      aria-label={`Step ${node.stage}: ${node.label.replace("\n", " ")}`}
      style={{ cursor: "pointer" }}
      onMouseEnter={() => onSelect(node.stage!)}
      onFocus={() => onSelect(node.stage!)}
      onClick={() => onSelect(node.stage!)}
      onKeyDown={(e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onSelect(node.stage!); } }}>
      {selected && (node.kind === "decision"
        ? <path d={`M${x + w / 2},${y - 5} L${x + w + 5},${y + h / 2} L${x + w / 2},${y + h + 5} L${x - 5},${y + h / 2} Z`}
            fill="none" stroke="var(--color-primary)" strokeWidth={1.5} opacity={0.5} />
        : <rect x={x - 4} y={y - 4} width={w + 8} height={h + 8} rx={node.kind === "terminus" ? (h + 8) / 2 : 11}
            fill="none" stroke="var(--color-primary)" strokeWidth={1.5} opacity={0.5} />)}
      {shape}
      {text}
      {node.stage != null && (
        <text x={x + 8} y={y + 13} fontSize={8.5} fontWeight={700} className="font-data"
          fill={on ? "var(--color-primary-deep)" : "var(--color-ink-faint)"} pointerEvents="none">
          {node.stage}
        </text>
      )}
    </g>
  );
}

function StageDetail({ step }: { step: SimStep }) {
  const word = step.status === "stop" ? "stopped here"
    : step.status === "warn" ? "worth a look"
    : step.status === "unknown" ? "depends on the moment" : "went through";
  return (
    <div data-testid="flow-detail">
      <div className="flex flex-wrap items-baseline gap-x-2">
        <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
          Step {step.stage}
        </span>
        <span className="text-[12px] text-ink-faint">{step.title}</span>
        <span className={cn("rounded-full px-1.5 py-0.5 text-[10px] font-medium",
          step.status === "stop" ? "bg-danger/10 text-danger"
            : step.status === "warn" ? "bg-warn/12 text-[#9a6516]"
            : step.status === "unknown" ? "bg-surface text-ink-soft"
            : "bg-ok/10 text-[#0c7a5c]")}>
          {word}
        </span>
      </div>
      <p className="mt-1 max-w-[68ch] text-[13px] font-medium leading-relaxed text-ink">{step.outcome}</p>
      <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">{step.because}</p>

      {step.detail && step.detail.length > 0 && (
        <ul className="mt-2 space-y-0.5">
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
  );
}

function NotReached({ stage }: { stage: number }) {
  return (
    <div data-testid="flow-detail-unreached">
      <div className="flex items-center gap-1.5">
        <CircleDashed aria-hidden className="size-3.5 text-ink-faint" />
        <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
          Step {stage} - never reached
        </span>
      </div>
      <p className="mt-1 max-w-[68ch] text-[13px] font-medium leading-relaxed text-ink">
        This request was turned away before it got here.
      </p>
      <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">
        Change the request above and it may get this far.
      </p>
    </div>
  );
}
