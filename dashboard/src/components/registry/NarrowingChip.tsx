import { useState } from "react";
import { cn } from "@/lib/utils";
import { ChevronRight } from "lucide-react";

/**
 * N-2b — the successor-narrowing annotation, bound to the `warnings` wire N-2a exposes (one
 * derivation, three doors — this renders it, never re-derives it). Two pieces that always travel
 * together: the inline amber chip ("successor narrows: image (input), tools, +2 more ▸") and the
 * expanded panel naming every loss. The read surface (Models rows) uses both; the import plan uses
 * the chip alone, full list inline.
 *
 * <p><b>Silence is the signal (the no-cry-wolf half, from N-2a's semantics):</b> callers render
 * NOTHING when `warnings` is empty/absent — a retired model whose successor fully covers it shows
 * only the plain `→ successor` edge. A chip that appeared on every successor edge would train
 * operators to click through the real one.
 *
 * <p><b>The formatter never drops information.</b> The wire strings are the single derivation's
 * exact output; {@link formatNarrowing} parses the six known shapes (input modality, output
 * modality, feature, streaming-lost, window-narrowed, window-dropped) into short display text + a
 * kind tag for the panel, and FALLS BACK TO THE VERBATIM STRING for anything it doesn't recognize —
 * a new warning shape added server-side renders raw rather than disappearing.
 */

export type NarrowingKind = "modality" | "feature" | "window" | "other";

export interface FormattedNarrowing {
  /** Short display text (e.g. "image (input)", "max output 8192 → 4096"); verbatim on fallback. */
  text: string;
  kind: NarrowingKind;
}

const INPUT_MODALITY = /^successor lacks input modality '(.+)'$/;
const OUTPUT_MODALITY = /^successor lacks output modality '(.+)'$/;
const FEATURE = /^successor lacks feature '(.+)'$/;
const STREAMING_LOST = /^streaming lost \(successor declares no_streaming\)$/;
const WINDOW_NARROWED = /^(max_input|max_output) narrowed: (\d+) -> (\d+)$/;
const WINDOW_DROPPED = /^(max_input|max_output) guarantee dropped \(was (\d+)\)$/;

export function formatNarrowing(warning: string): FormattedNarrowing {
  let m = warning.match(INPUT_MODALITY);
  if (m) return { text: `${m[1]} (input)`, kind: "modality" };
  m = warning.match(OUTPUT_MODALITY);
  if (m) return { text: `${m[1]} (output)`, kind: "modality" };
  m = warning.match(FEATURE);
  if (m) return { text: m[1].replace(/_/g, " "), kind: "feature" };
  if (STREAMING_LOST.test(warning)) return { text: "streaming", kind: "feature" };
  m = warning.match(WINDOW_NARROWED);
  if (m) return { text: `${m[1].replace("_", " ")} narrowed: ${m[2]} -> ${m[3]}`, kind: "window" };
  m = warning.match(WINDOW_DROPPED);
  if (m) return { text: `${m[1].replace("_", " ")} guarantee dropped (was ${m[2]})`, kind: "window" };
  return { text: warning, kind: "other" };   // never drop information — verbatim fallback
}

const INLINE_CAP = 3;

/** The inline amber chip. `onToggle` present ⇒ expandable (chevron + button semantics). */
export function NarrowingChip({ warnings, open, onToggle, capped = true }: {
  warnings: string[];
  open?: boolean;
  onToggle?: () => void;
  /** false ⇒ full list inline (the import-plan use); true ⇒ first 3 + "+N more". */
  capped?: boolean;
}) {
  if (warnings.length === 0) return null;   // SILENCE — never render an empty chip
  const names = warnings.map((w) => formatNarrowing(w).text);
  const shown = capped ? names.slice(0, INLINE_CAP) : names;
  const extra = names.length - shown.length;

  const body = (
    <>
      <span className="font-medium">successor narrows: {shown.join(", ")}</span>
      {extra > 0 && <span className="opacity-80">+{extra} more</span>}
      {onToggle && (
        <ChevronRight aria-hidden className={cn("size-3 transition-transform", open && "rotate-90")} />
      )}
    </>
  );
  const cls = "inline-flex items-center gap-1.5 rounded-lg border border-[#e8c98f] bg-warn/12 " +
      "px-2.5 py-0.5 text-[12px] text-[#8a5300]";

  return onToggle ? (
    <button type="button" onClick={onToggle} aria-expanded={open} className={cn(cls, "select-none")}>
      {body}
    </button>
  ) : (
    <span className={cls}>{body}</span>
  );
}

/** The expanded panel: every loss named, with its kind, plus the honest standing-property note. */
export function NarrowingPanel({ warnings, successor }: { warnings: string[]; successor: string }) {
  const rows = warnings.map(formatNarrowing);
  return (
    <div className="rounded-lg border border-[#e8c98f] bg-[#fdf8ee] px-3.5 py-3">
      <h4 className="mb-1.5 text-[11.5px] font-medium tracking-[0.01em] text-[#8a5300]">
        Callers routed to <span className="font-data">{successor}</span> lose
      </h4>
      <div>
        {rows.map((r, i) => (
          <div key={i} className="flex items-baseline gap-2 py-0.5 text-[12.5px] text-ink">
            <span aria-hidden className="text-[#8a5300]">-</span>
            <span>{r.text}</span>
            <span className="ml-auto whitespace-nowrap text-[10.5px] text-ink-faint">{r.kind}</span>
          </div>
        ))}
      </div>
      <p className="mt-2 text-[11px] leading-relaxed text-ink-faint">
        Derived from the capability delta at the edge. The write that set this successor{" "}
        <em>succeeded</em> - this is a standing property of the registry, not a rejection.
      </p>
    </div>
  );
}

/** A NarrowingChip + NarrowingPanel pair with local open state — the Models-row composition. */
export function NarrowingDisclosure({ warnings, successor }: { warnings: string[]; successor: string }) {
  const [open, setOpen] = useState(false);
  if (warnings.length === 0) return null;
  return (
    <>
      <NarrowingChip warnings={warnings} open={open} onToggle={() => setOpen((o) => !o)} />
      {open && (
        <div className="mt-2">
          <NarrowingPanel warnings={warnings} successor={successor} />
        </div>
      )}
    </>
  );
}
