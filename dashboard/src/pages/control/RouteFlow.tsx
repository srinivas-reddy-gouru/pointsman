import { SignalMotion } from "@/components/control/SignalMotion";
import { useEffect, useId, useRef, useState } from "react";
import { CircleDashed, Maximize2, Minus, Plus } from "lucide-react";
import { cn } from "@/lib/utils";
import type { SimPath, SimStep } from "@/pages/control/routeSim";
import {
  CABLES, NODE_BY_ID, NODE_H, NODE_W, NODES, cablePath, fitView, inputPos, livePath, portPos,
  type GraphNode, type NodeId,
} from "@/pages/control/routeGraph";

/**
 * The routing flow as a node canvas: cards with input and output ports, curved cables between them,
 * pan, zoom and drag - the vocabulary of a pipeline editor rather than of a printed diagram.
 *
 * <p><b>How this came about.</b> Four earlier attempts (a row of boxes, then a boxes-and-diamonds
 * flowchart, then three drawn directions) were all rejected, and rightly: I was iterating on my own
 * taste without ever seeing what the user saw. The direction was settled by asking; this is the one
 * they picked.
 *
 * <p><b>Nodes are HTML, cables are SVG, both inside one transformed layer.</b> That is how n8n and
 * React Flow do it, for the same reasons: a node keeps real text rendering and can be a real
 * focusable control - so the graph is tab-reachable and legible to a screen reader, which SVG
 * {@code <text>} inside a {@code role="button"} group never quite manages - while cables get SVG's
 * curves. One shared transform keeps the two layers locked together at any zoom.
 *
 * <p><b>Decisions get two labelled output ports, not two arrowheads.</b> That is the canvas idiom,
 * and it puts "yes"/"no" exactly where the cable leaves the card - which is where a reader looks to
 * answer "and if it doesn't?".
 *
 * <p><b>The lit path is computed, never inferred.</b> {@code livePath} reads the structured booleans
 * the simulation returns; working the highlighting out by matching explanation text would drift from
 * the prose the first time a sentence was reworded.
 *
 * <p>Geometry, port maths and the live-path rules live in {@code routeGraph.ts} so they can be
 * tested without a DOM. This file is interaction and paint.
 */

const MIN_Z = 0.4;
const MAX_Z = 1.6;

export function RouteFlow({ steps, path, selected, onSelect }: {
  steps: SimStep[];
  path: SimPath;
  selected: number;
  onSelect: (stage: number) => void;
}) {
  const [motion, setMotion] = useState(true);
  const arrowId = useId();
  const byStage = new Map(steps.map((s) => [s.stage, s]));
  const live = livePath(path);
  const active = byStage.get(selected) ?? null;

  const viewportRef = useRef<HTMLDivElement>(null);
  const [view, setView] = useState({ x: 24, y: 16, z: 0.9 });
  // Node positions are state so a viewer can drag them about; the layout is only a starting point.
  const [pos, setPos] = useState<Record<string, { x: number; y: number }>>(
    () => Object.fromEntries(NODES.map((n) => [n.id, { x: n.x, y: n.y }])));

  const drag = useRef<{
    kind: "pan" | "node"; id?: NodeId; sx: number; sy: number; ox: number; oy: number; moved: boolean;
  } | null>(null);

  // Plain function, not a useCallback: the maths lives in routeGraph.fitView (pure and tested),
  // and the memoized version was one the React Compiler could not preserve.
  const fit = () => {
    const el = viewportRef.current;
    if (el) setView(fitView(el.clientWidth || 900, el.clientHeight || 420, 56, MIN_Z, MAX_Z));
  };

  // Fit once the viewport has a width. The graph was compacted so this lands near 0.9 rather than
  // the 0.46 that made the first render an unreadable smudge.
  useEffect(() => {
    const el = viewportRef.current;
    if (el) setView(fitView(el.clientWidth || 900, el.clientHeight || 420, 56, MIN_Z, MAX_Z));
  }, []);

  // One pointer drag: on the background it pans the canvas, on a card it moves that card.
  useEffect(() => {
    const move = (e: PointerEvent) => {
      const d = drag.current;
      if (!d) return;
      const dx = e.clientX - d.sx;
      const dy = e.clientY - d.sy;
      if (Math.abs(dx) > 3 || Math.abs(dy) > 3) d.moved = true;
      if (d.kind === "pan") {
        setView((v) => ({ ...v, x: d.ox + dx, y: d.oy + dy }));
      } else if (d.id) {
        const id = d.id;
        setPos((p) => ({ ...p, [id]: { x: d.ox + dx / view.z, y: d.oy + dy / view.z } }));
      }
    };
    const up = () => { drag.current = null; };
    window.addEventListener("pointermove", move);
    window.addEventListener("pointerup", up);
    return () => {
      window.removeEventListener("pointermove", move);
      window.removeEventListener("pointerup", up);
    };
  }, [view.z]);

  const onWheel = (e: React.WheelEvent) => {
    const el = viewportRef.current;
    if (!el) return;
    e.preventDefault();
    const r = el.getBoundingClientRect();
    const px = e.clientX - r.left;
    const py = e.clientY - r.top;
    setView((v) => {
      const z = Math.min(MAX_Z, Math.max(MIN_Z, v.z * (e.deltaY < 0 ? 1.08 : 0.926)));
      const k = z / v.z;
      return { z, x: px - (px - v.x) * k, y: py - (py - v.y) * k };
    });
  };

  const at = (id: NodeId): GraphNode => ({ ...NODE_BY_ID[id], ...pos[id] });
  // A rejected request never produces an answer, and a served one is never turned away: exactly one
  // of those two termini belongs on the canvas at a time.
  const hidden: NodeId = path.rejected ? "answer" : "rejected";

  return (
    <div data-testid="route-flow" className="routing-graph" data-motion={motion}>
      <div className="signal-toolbar"><div><h3>Decision map</h3><p>Scenario preview | highlighted path is simulated | no provider calls</p></div><SignalMotion playing={motion} onChange={setMotion} /></div>
      <div
        ref={viewportRef}
        onWheel={onWheel}
        onPointerDown={(e) => {
          if ((e.target as HTMLElement).closest("[data-node]")) return;
          drag.current = { kind: "pan", sx: e.clientX, sy: e.clientY, ox: view.x, oy: view.y, moved: false };
        }}
        className="route-graph-viewport relative h-[430px] cursor-grab overflow-hidden active:cursor-grabbing"
        style={{
          backgroundImage: "radial-gradient(var(--color-hairline) 1px, transparent 1px)",
          backgroundSize: `${22 * view.z}px ${22 * view.z}px`,
          backgroundPosition: `${view.x}px ${view.y}px`,
        }}
      >
        <div className="absolute left-0 top-0 origin-top-left"
          style={{ transform: `translate(${view.x}px, ${view.y}px) scale(${view.z})` }}>

          {/* Cables sit under the cards, so a card never hides behind its own wire. */}
          <svg className="pointer-events-none absolute left-0 top-0 overflow-visible" width={1} height={1} aria-hidden>
            <defs>
              <marker id={arrowId} viewBox="0 0 10 10" refX="8" refY="5" markerWidth="5" markerHeight="5"
                orient="auto-start-reverse">
                <path d="M0,1 L9,5 L0,9" fill="none" stroke="var(--color-primary)" strokeWidth={1.8}
                  strokeLinecap="round" strokeLinejoin="round" />
              </marker>
            </defs>
            {CABLES.filter((c) => c.to !== hidden).map((c) => {
              const on = live.cables.has(c.id);
              const d = cablePath(portPos(at(c.from), c.fromPort), inputPos(at(c.to)), c.loop);
              return (
                <g key={c.id} data-cable={c.id} data-on={on}>
                  {/* a soft under-glow, so a lit cable reads even where it crosses a dim one */}
                  {on && <path d={d} fill="none" stroke="var(--color-primary)" strokeWidth={8}
                    strokeLinecap="round" opacity={0.11} />}
                  <path d={d} fill="none"
                    stroke={on ? "var(--color-primary)" : "#d3d7e0"}
                    strokeWidth={on ? 2.4 : 1.4}
                    strokeDasharray={c.loop ? "5 5" : undefined}
                    opacity={!on && c.loop ? 0.5 : 1}
                    markerEnd={on ? `url(#${arrowId})` : undefined} />
                  {on && <path d={d} className="route-signal" fill="none" stroke="var(--color-primary-deep)"
                    strokeWidth={3.2} strokeDasharray="5 27" strokeLinecap="round" />}
                </g>
              );
            })}
          </svg>

          {NODES.filter((n) => n.id !== hidden).map((base) => {
            const n = at(base.id);
            const step = n.stage ? byStage.get(n.stage) : undefined;
            return (
              <NodeCard key={n.id} node={n} step={step} on={live.nodes.has(n.id)}
                selected={!!n.stage && n.stage === selected}
                onSelect={onSelect}
                onDragStart={(e) => {
                  drag.current = { kind: "node", id: n.id, sx: e.clientX, sy: e.clientY,
                    ox: n.x, oy: n.y, moved: false };
                }}
                wasDragged={() => !!drag.current?.moved} />
            );
          })}
        </div>

        <div className="absolute right-3 top-3 flex gap-1 rounded-(--radius-control) border border-hairline bg-ground/90 p-1 shadow-(--shadow-card)">
          <IconBtn label="Zoom in" onClick={() => setView((v) => ({ ...v, z: Math.min(MAX_Z, v.z * 1.15) }))}>
            <Plus className="size-3.5" />
          </IconBtn>
          <IconBtn label="Zoom out" onClick={() => setView((v) => ({ ...v, z: Math.max(MIN_Z, v.z / 1.15) }))}>
            <Minus className="size-3.5" />
          </IconBtn>
          <IconBtn label="Fit to view" onClick={fit}><Maximize2 className="size-3.5" /></IconBtn>
          <button type="button" className="px-2 text-xs text-ink-soft" onClick={() => {
            setPos(Object.fromEntries(NODES.map((n) => [n.id, { x: n.x, y: n.y }]))); fit();
          }}>Reset layout</button>
        </div>

        <div className="pointer-events-none absolute bottom-3 left-3 text-[10.5px] text-ink-faint">
          drag to pan &middot; scroll to zoom &middot; drag a card to move it
        </div>
      </div>

      <div id="route-flow-detail" aria-live="polite"
        className="border-t border-hairline bg-surface/40 px-4 py-3.5">
        {active ? <StageDetail step={active} /> : <NotReached stage={selected} />}
      </div>
    </div>
  );
}

function IconBtn({ label, onClick, children }: {
  label: string; onClick: () => void; children: React.ReactNode;
}) {
  return (
    <button type="button" aria-label={label} title={label} onClick={onClick}
      className="flex size-6 items-center justify-center rounded-md text-ink-soft transition-colors hover:bg-surface hover:text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
      {children}
    </button>
  );
}

/**
 * One node: an icon tile, a title, a subtitle, and a labelled port per outgoing branch.
 *
 * <p>The first pass drew these as text boxes with a hairline stripe, which is why the canvas read
 * as a wireframe. A node needs a tile with real weight at its left edge - it is what the eye latches
 * onto at a glance and what tells you the thing is a step and not a caption.
 *
 * <p>Off-path nodes are DESATURATED, not made translucent. Blanket opacity fades the border and the
 * text at the same rate and the result looks unfinished rather than deliberate; a grey tile with
 * full-strength ink stays crisp while still visibly not being part of the route.
 */
function NodeCard({ node, step, on, selected, onSelect, onDragStart, wasDragged }: {
  node: GraphNode; step?: SimStep; on: boolean; selected: boolean;
  onSelect: (stage: number) => void;
  onDragStart: (e: React.PointerEvent) => void;
  wasDragged: () => boolean;
}) {
  const interactive = node.stage != null;
  const decisive = node.kind === "decision";
  const tone: "off" | "stop" | "warn" | "unknown" | "on" = !on ? "off"
    : decisive && step?.status === "stop" ? "stop"
    : decisive && step?.status === "warn" ? "warn"
    : decisive && step?.status === "unknown" ? "unknown" : "on";

  // A drag that moved the card must not also count as a click selecting it.
  const select = () => { if (interactive && !wasDragged()) onSelect(node.stage!); };

  const skin = {
    off:     { border: "border-hairline", ring: "", tile: "bg-surface text-ink-faint", title: "text-ink-soft" },
    on:      { border: "border-primary/50", ring: "shadow-[0_1px_2px_rgb(20_24_60/0.05),0_8px_20px_-10px_rgb(53_101_240/0.35)]",
               tile: "bg-primary text-white", title: "text-ink" },
    warn:    { border: "border-warn/70", ring: "shadow-[0_1px_2px_rgb(20_24_60/0.05),0_8px_20px_-10px_rgb(232_161_60/0.45)]",
               tile: "bg-warn text-white", title: "text-ink" },
    stop:    { border: "border-danger/70", ring: "shadow-[0_1px_2px_rgb(20_24_60/0.05),0_8px_20px_-10px_rgb(229_72_77/0.45)]",
               tile: "bg-danger text-white", title: "text-ink" },
    unknown: { border: "border-hairline", ring: "shadow-(--shadow-card)", tile: "bg-ink-soft text-white", title: "text-ink" },
  }[tone];

  const end = node.kind === "end" && on;

  return (
    <div
      data-node={node.id}
      data-testid={`flow-node-${node.id}`}
      data-stage={node.stage}
      data-on={on}
      data-status={step?.status ?? "not-reached"}
      role={interactive ? "button" : undefined}
      tabIndex={interactive ? 0 : undefined}
      aria-pressed={interactive ? selected : undefined}
      aria-controls={interactive ? "route-flow-detail" : undefined}
      aria-label={interactive ? `Step ${node.stage}: ${node.title}` : undefined}
      onPointerDown={onDragStart}
      onMouseEnter={select}
      onFocus={select}
      onClick={select}
      onKeyDown={(e) => {
        if (interactive && (e.key === "Enter" || e.key === " ")) {
          e.preventDefault();
          onSelect(node.stage!);
        }
      }}
      className={cn(
        "route-node absolute flex select-none items-start gap-2 rounded-xl border bg-ground px-2.5 py-2.5",
        "outline-none transition-[box-shadow,border-color]",
        interactive && "cursor-grab active:cursor-grabbing",
        end ? "border-ok/60 shadow-[0_1px_2px_rgb(20_24_60/0.05),0_8px_20px_-10px_rgb(23_179_137/0.4)]"
            : cn(skin.border, skin.ring),
        selected && "ring-2 ring-primary/40",
      )}
      style={{ left: node.x, top: node.y, width: NODE_W, minHeight: NODE_H }}
    >
      <span aria-hidden
        className={cn("flex size-7 flex-none items-center justify-center self-start rounded-lg",
          end ? "bg-ok text-white" : skin.tile)}>
        <NodeGlyph kind={node.kind} />
      </span>

      <span className="min-w-0 flex-1">
        <span className={cn("block text-[12.5px] font-semibold leading-[1.25]",
          end ? "text-ink" : skin.title)}>
          {node.title}
        </span>
        {node.subtitle && (
          <span className={cn("mt-0.5 block text-[10.5px] leading-[1.3]",
            on ? "text-ink-soft" : "text-ink-faint")}>
            {node.subtitle}
          </span>
        )}
      </span>

      {node.hasInput && (
        <span aria-hidden
          className={cn("absolute -left-[5px] top-1/2 size-[10px] -translate-y-1/2 rounded-full border-2 border-ground",
            on ? "bg-primary" : "bg-[#d3d7e0]")} />
      )}

      {node.outputs.map((p, i) => {
        const multi = node.outputs.length > 1;
        const top = multi ? (i === 0 ? 24 : 45) : NODE_H / 2;
        return (
          <span key={p.id} aria-hidden className="absolute -right-[5px]" style={{ top: top - 5 }}>
            <span className={cn("block size-[10px] rounded-full border-2 border-ground",
              on ? "bg-primary" : "bg-[#d3d7e0]")} />
            {p.label && (
              <span className={cn("absolute left-[15px] top-1/2 -translate-y-1/2 whitespace-nowrap font-data text-[9.5px] font-medium",
                on ? "text-primary-deep" : "text-ink-faint")}>
                {p.label}
              </span>
            )}
          </span>
        );
      })}
    </div>
  );
}

/** A glyph per node kind - a canvas node is recognised by its tile before its label is read. */
function NodeGlyph({ kind }: { kind: GraphNode["kind"] }) {
  const p = { fill: "none", stroke: "currentColor", strokeWidth: 2,
    strokeLinecap: "round" as const, strokeLinejoin: "round" as const };
  switch (kind) {
    case "start":
      return <svg width="14" height="14" viewBox="0 0 24 24" {...p}><path d="M5 12h14" /><path d="M13 6l6 6-6 6" /></svg>;
    case "decision":
      return <svg width="14" height="14" viewBox="0 0 24 24" {...p}><path d="M18 4v6a2 2 0 0 1-2 2H4" /><path d="M18 20v-6a2 2 0 0 0-2-2H4" /><path d="M8 8L4 12l4 4" /></svg>;
    case "action":
      return <svg width="14" height="14" viewBox="0 0 24 24" {...p}><rect x="3" y="5" width="18" height="14" rx="2" /><path d="M8 10h8M8 14h5" /></svg>;
    case "end":
      return <svg width="14" height="14" viewBox="0 0 24 24" {...p}><path d="M20 6L9 17l-5-5" /></svg>;
    case "recover":
      return <svg width="14" height="14" viewBox="0 0 24 24" {...p}><path d="M3 12a9 9 0 1 0 3-6.7" /><path d="M3 4v5h5" /></svg>;
  }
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
