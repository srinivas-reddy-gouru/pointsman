import { ChevronRight, CircleDashed } from "lucide-react";
import { cn } from "@/lib/utils";
import type { SimStep, StepStatus } from "@/pages/control/routeSim";
import { STAGES } from "@/pages/control/routingCopy";

/**
 * The routing flow as a diagram you can point at.
 *
 * <p><b>Why a diagram and not just prose.</b> Routing is a sequence with branches, and a sequence
 * with branches is the thing prose is worst at. Four paragraphs make a reader hold four states in
 * their head and infer the arrows; four boxes with arrows drawn in do that work for them.
 *
 * <p><b>Why it is the same thing as the walkthrough, not a picture beside it.</b> A static diagram
 * would answer "what are the stages" and leave "what happened to MY request" to a separate list,
 * and the reader would have to align the two by eye. Instead the diagram IS the trace: it lights up
 * the path the request took, dims the stages it never reached, and colours each node by what
 * happened there. Hovering explains a stage; the request you built decides what the explanation
 * says.
 *
 * <p><b>The one thing this must not do</b> is imply a stage ran when it did not. A request rejected
 * at stage 1 never reaches stages 2-4, so those nodes render explicitly as "not reached" rather
 * than merely uncoloured - an absence a reader could otherwise read as "fine".
 *
 * <h2>Interaction</h2>
 * Hover previews, click pins, and the shared panel below the diagram carries the detail. A shared
 * panel rather than floating tooltips is deliberate: tooltips clip, cannot be read on a touch
 * screen, and cannot hold the per-group match reasons that are the most useful thing here. Each
 * node is a real button, so the whole diagram is keyboard-reachable and the panel is announced
 * through aria-live.
 */

/** Short labels for the diagram. The full titles live on the stage cards; a box needs three words. */
const NODE_LABEL: Record<number, string> = {
  1: "Which model?",
  2: "Who could answer?",
  3: "Pick one",
  4: "If it fails",
};

const NODE_STYLE: Record<StepStatus, { box: string; dot: string; word: string }> = {
  ok: { box: "border-ok/40 bg-ok/[0.07]", dot: "bg-ok", word: "went through" },
  warn: { box: "border-warn/50 bg-warn/[0.09]", dot: "bg-warn", word: "worth a look" },
  stop: { box: "border-danger/45 bg-danger/[0.07]", dot: "bg-danger", word: "stopped here" },
  unknown: { box: "border-hairline bg-surface", dot: "bg-ink-faint", word: "depends on the moment" },
};

const NOT_REACHED = {
  box: "border-dashed border-hairline bg-transparent",
  dot: "bg-hairline",
  word: "never reached",
};

export function RouteFlow({ steps, selected, onSelect }: {
  steps: SimStep[];
  /** The stage whose detail the panel is showing. */
  selected: number;
  onSelect: (stage: number) => void;
}) {
  const byStage = new Map(steps.map((s) => [s.stage, s]));
  const active = byStage.get(selected) ?? null;
  const lastReached = Math.max(...steps.map((s) => s.stage), 0);

  return (
    <div data-testid="route-flow">
      {/* ── the diagram ── */}
      <div className="flex flex-wrap items-stretch gap-1 px-4 py-4">
        <Terminus label="A request arrives" />
        {STAGES.map((stage) => {
          const step = byStage.get(stage.n);
          const reached = !!step;
          const style = step ? NODE_STYLE[step.status] : NOT_REACHED;
          const isSelected = selected === stage.n;
          return (
            <div key={stage.n} className="flex items-stretch">
              <Connector dimmed={!reached} />
              <button
                type="button"
                data-testid={`flow-node-${stage.n}`}
                data-reached={reached}
                data-status={step?.status ?? "not-reached"}
                aria-pressed={isSelected}
                aria-controls="route-flow-detail"
                onMouseEnter={() => onSelect(stage.n)}
                onFocus={() => onSelect(stage.n)}
                onClick={() => onSelect(stage.n)}
                title={reached ? undefined : "This request never got this far."}
                className={cn(
                  "w-[128px] rounded-(--radius-control) border px-2.5 py-2 text-left transition-all",
                  "hover:shadow-(--shadow-card) focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary/40",
                  style.box,
                  isSelected && "ring-2 ring-primary/45",
                  !reached && "opacity-55",
                )}
              >
                <span className="flex items-center gap-1.5">
                  <span aria-hidden className={cn("size-1.5 flex-none rounded-full", style.dot)} />
                  <span className="text-[10px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
                    Step {stage.n}
                  </span>
                </span>
                <span className="mt-0.5 block text-[12.5px] font-medium leading-snug text-ink">
                  {NODE_LABEL[stage.n]}
                </span>
                <span className="mt-0.5 block text-[10.5px] leading-snug text-ink-faint">
                  {style.word}
                </span>
              </button>
            </div>
          );
        })}
        <Connector dimmed={lastReached < STAGES.length} />
        <Terminus label={lastReached === 0 || byStage.get(1)?.status === "stop"
          ? "No answer" : "An answer comes back"}
          tone={byStage.get(1)?.status === "stop" ? "stop" : "end"} />
      </div>

      {/* ── the shared detail panel ── */}
      <div id="route-flow-detail" aria-live="polite"
        className="border-t border-hairline bg-surface/40 px-4 py-3.5">
        {active ? <StageDetail step={active} /> : <NotReached stage={selected} />}
      </div>
    </div>
  );
}

function Connector({ dimmed }: { dimmed: boolean }) {
  return (
    <span aria-hidden className={cn("flex items-center px-0.5", dimmed && "opacity-30")}>
      <ChevronRight className="size-4 text-ink-faint" />
    </span>
  );
}

function Terminus({ label, tone = "start" }: { label: string; tone?: "start" | "end" | "stop" }) {
  return (
    <span className={cn(
      "flex w-[104px] items-center rounded-full border px-3 py-2 text-[11.5px] font-medium leading-snug",
      tone === "stop" ? "border-danger/40 bg-danger/[0.06] text-danger"
        : tone === "end" ? "border-ok/40 bg-ok/[0.07] text-[#0c7a5c]"
        : "border-hairline bg-ground text-ink-soft",
    )}>
      {label}
    </span>
  );
}

/** The hovered stage's outcome, reason, and per-option detail. */
function StageDetail({ step }: { step: SimStep }) {
  const style = NODE_STYLE[step.status];
  return (
    <div data-testid="flow-detail">
      <div className="flex flex-wrap items-baseline gap-x-2">
        <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
          Step {step.stage}
        </span>
        <span className="text-[12px] text-ink-faint">{step.title}</span>
        <span className={cn("inline-flex items-center gap-1 rounded-full px-1.5 py-0.5 text-[10px] font-medium",
          step.status === "stop" ? "bg-danger/10 text-danger"
            : step.status === "warn" ? "bg-warn/12 text-[#9a6516]"
            : step.status === "unknown" ? "bg-surface text-ink-soft"
            : "bg-ok/10 text-[#0c7a5c]")}>
          <span aria-hidden className={cn("size-1.5 rounded-full", style.dot)} />
          {style.word}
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

/**
 * A stage the request never got to. Said explicitly, because a blank panel or an uncoloured box
 * reads as "nothing to report here", and "we never got this far" is a different fact.
 */
function NotReached({ stage }: { stage: number }) {
  const doc = STAGES.find((s) => s.n === stage);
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
        {doc
          ? `Normally this is where Pointsman would ${doc.title.charAt(0).toLowerCase()}${doc.title.slice(1)}.`
          : "This stage did not run."}{" "}
        Change the request above and it may get this far.
      </p>
    </div>
  );
}
