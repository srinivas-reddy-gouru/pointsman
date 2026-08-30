import { useCallback, useEffect, useRef, useState } from "react";
import { CircleDashed, Maximize2, Minus, Plus } from "lucide-react";
import { cn } from "@/lib/utils";
import type { SimPath, SimStep } from "@/pages/control/routeSim";
import {
  CABLES, NODE_BY_ID, NODE_H, NODE_W, NODES, cablePath, graphBounds, inputPos, livePath, portPos,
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

const KIND_ACCENT: Record<GraphNode["kind"], string> = {
  start: "bg-ink",
  decision: "bg-primary",
  action: "bg-primary",
  end: "bg-ok",
  recover: "bg-warn",
};

const MIN_Z = 0.4;
const MAX_Z = 1.6;

export function RouteFlow({ steps, path, selected, onSelect }: {
  steps: SimStep[];
  path: SimPath;
  selected: number;
  onSelect: (stage: number) => void;
}) {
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

  const fit = useCallback(() => {
    const el = viewportRef.current;
    if (!el) return;
    const b = graphBounds();
    const w = el.clientWidth || 900;
    const h = el.clientHeight || 420;
    const gw = b.maxX - b.minX;
    const gh = b.maxY - b.minY;
    if (gw <= 0 || gh <= 0) return;
    const z = Math.min(MAX_Z, Math.max(MIN_Z, Math.min((w - 56) / gw, (h - 56) / gh)));
    setView({ z, x: (w - gw * z) / 2 - b.minX * z, y: (h - gh * z) / 2 - b.minY * z });
  }, []);

  // Fit once the viewport has a width. The graph was compacted so this lands near 0.9
  // rather than the 0.46 that made the first render an unreadable smudge.
  useEffect(() => { fit(); }, [fit]);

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
    <div data-testid="route-flow">
      <div
        ref={viewportRef}
        onWheel={onWheel}
        onPointerDown={(e) => {
          if ((e.target as HTMLElement).closest("[data-node]")) return;
          drag.current = { kind: "pan", sx: e.clientX, sy: e.clientY, ox: view.x, oy: view.y, moved: false };
        }}
        className="relative h-[400px] cursor-grab overflow-hidden bg-surface/40 active:cursor-grabbing"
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
              <marker id="rf-tip" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="5" markerHeight="5"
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
                  {on && <path d={d} fill="none" stroke="var(--color-primary)" strokeWidth={7}
                    strokeLinecap="round" opacity={0.13} />}
                  <path d={d} fill="none"
                    stroke={on ? "var(--color-primary)" : "var(--color-hairline)"}
                    strokeWidth={on ? 2 : 1.5}
                    strokeDasharray={c.loop ? "5 4" : undefined}
                    markerEnd={on ? "url(#rf-tip)" : undefined} />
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

/** One node: a card with an input port, a title, and a labelled port per outgoing branch. */
function NodeCard({ node, step, on, selected, onSelect, onDragStart, wasDragged }: {
  node: GraphNode; step?: SimStep; on: boolean; selected: boolean;
  onSelect: (stage: number) => void;
  onDragStart: (e: React.PointerEvent) => void;
  wasDragged: () => boolean;
}) {
  const interactive = node.stage != null;
  const tone = !on ? "off"
    : step?.status === "stop" ? "stop"
    : step?.status === "warn" ? "warn"
    : step?.status === "unknown" ? "unknown" : "on";

  // A drag that moved the card must not also count as a click selecting it.
  const select = () => { if (interactive && !wasDragged()) onSelect(node.stage!); };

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
        "absolute select-none rounded-[11px] border bg-ground",
        interactive && "cursor-grab active:cursor-grabbing",
        tone === "off" ? "border-hairline opacity-55"
          : tone === "stop" ? "border-danger/55 shadow-(--shadow-card)"
          : tone === "warn" ? "border-warn/60 shadow-(--shadow-card)"
          : tone === "unknown" ? "border-hairline shadow-(--shadow-card)"
          : "border-primary/45 shadow-(--shadow-card)",
        selected && "ring-2 ring-primary/45",
      )}
      style={{ left: node.x, top: node.y, width: NODE_W, minHeight: NODE_H }}
    >
      {/* the accent rail down the left edge: what makes a card read as a node and not a box */}
      <span aria-hidden className={cn("absolute left-0 top-0 h-full w-[3px] rounded-l-[10px]",
        on ? KIND_ACCENT[node.kind] : "bg-hairline")} />

      {node.hasInput && (
        <span aria-hidden
          className={cn("absolute -left-[5px] top-1/2 size-[9px] -translate-y-1/2 rounded-full border-2 border-ground",
            on ? "bg-primary" : "bg-hairline")} />
      )}

      <div className="py-2 pl-3.5 pr-3">
        <div className="text-[12px] font-semibold leading-snug text-ink">{node.title}</div>
        {node.subtitle && (
          <div className="mt-0.5 text-[10.5px] leading-snug text-ink-faint">{node.subtitle}</div>
        )}
      </div>

      {node.outputs.map((p, i) => {
        const multi = node.outputs.length > 1;
        const top = multi ? (i === 0 ? 21 : 40) : NODE_H / 2;
        return (
          <span key={p.id} aria-hidden className="absolute -right-[5px]" style={{ top: top - 4.5 }}>
            <span className={cn("block size-[9px] rounded-full border-2 border-ground",
              on ? "bg-primary" : "bg-hairline")} />
            {p.label && (
              <span className={cn("absolute left-[13px] top-1/2 -translate-y-1/2 font-data text-[9px] font-medium",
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
