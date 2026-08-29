import { useState } from "react";
import { BookOpen, ChevronDown, ChevronRight } from "lucide-react";
import { cn } from "@/lib/utils";

/**
 * The teaching block the learning and cache surfaces owe a first-time reader.
 *
 * <p>The Guardrails page set the shape and this reuses it: a page may show state, but it must also
 * carry the story that makes the state legible. These screens failed that harder than any other -
 * they render alpha, beta and posterior means, which mean nothing to anyone who has not read a
 * bandit paper, and a reader who cannot decode a number will either ignore the page or, worse,
 * trust a number they have misread.
 *
 * <p>Collapsed by default and remembered nowhere: an operator who has learned the notation should
 * not have to dismiss this every visit, but neither should a newcomer have to go looking for it.
 * The summary line is always visible, so the guide announces what it teaches before it is opened.
 *
 * <p>Two rules the copy inside must keep, both inherited from the guardrails rulings:
 * <ul>
 *   <li>No state-age claims. The guide explains notation, never asserts how fresh the data is -
 *       that is the liveness strip's job, and it reads the actual timestamps.</li>
 *   <li>A measurement is never dressed as a judgement. "The router favours this arm" is an
 *       observation; "this arm is best" is a verdict the data does not support.</li>
 * </ul>
 */
export function ReadingGuide({ summary, children, className }: {
  summary: string;
  children: React.ReactNode;
  className?: string;
}) {
  const [open, setOpen] = useState(false);
  return (
    <div className={cn("mb-3 rounded-(--radius-control) border border-hairline bg-surface", className)}>
      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="flex w-full items-center gap-2 px-3.5 py-2.5 text-left text-[12.5px] font-medium text-ink-soft hover:text-ink">
        <BookOpen aria-hidden className="size-4 flex-none opacity-70" />
        <span className="flex-1">{summary}</span>
        {open ? <ChevronDown aria-hidden className="size-4 flex-none opacity-60" />
              : <ChevronRight aria-hidden className="size-4 flex-none opacity-60" />}
      </button>
      {open && (
        <div className="space-y-2.5 border-t border-hairline px-3.5 pb-3.5 pt-3 text-[12.5px] leading-relaxed text-ink-soft">
          {children}
        </div>
      )}
    </div>
  );
}

/** One term and its plain-language meaning. The term is the thing on screen, verbatim. */
export function Term({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <p>
      <b className="font-medium text-ink">{label}</b>{" "}{children}
    </p>
  );
}
