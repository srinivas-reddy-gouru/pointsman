import { useState } from "react";
import { Check, Copy } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import type { IssuedKey } from "@/lib/keys";

/**
 * The once-only key reveal — a MOMENT (aurora). The raw key is shown here and nowhere else:
 * held only in the parent's React state, never persisted, never re-fetchable. The warning and
 * the ready-to-paste curl make "store it now" unmistakable.
 *
 * onTest hands the raw key back UP (never sideways to storage) so the payoff can fire a real
 * /v1 call with it — the only place besides this reveal that the raw key travels.
 */
export function KeyReveal({
  issued,
  exampleModel,
  onTest,
  onDone,
}: {
  issued: IssuedKey;
  /** A REAL model for the curl snippet when the key is unscoped (first enabled model). */
  exampleModel?: string;
  onTest: (rawKey: string) => void;
  onDone: () => void;
}) {
  const [copied, setCopied] = useState(false);
  const model = (issued.allowed_models && issued.allowed_models[0]) || exampleModel || "<model-id>";

  const curl = `curl https://your-gateway/v1/chat/completions \\
  -H "Authorization: Bearer ${issued.key}" \\
  -H "Content-Type: application/json" \\
  -d '{"model":"${model}","messages":[{"role":"user","content":"Hello"}]}'`;

  async function copy() {
    try {
      await navigator.clipboard.writeText(issued.key);
      setCopied(true);
      setTimeout(() => setCopied(false), 1600);
    } catch {
      /* clipboard blocked — the field is selectable as a fallback */
    }
  }

  return (
    <AuroraWash className="rounded-(--radius-card) border border-hairline p-6 sm:p-8">
      {/* a MOMENT: the reveal rises in rather than appearing */}
      <div className="animate-rise-in mx-auto max-w-lg">
        <h2 className="text-xl font-semibold tracking-tight text-ink">
          {issued.label ? `"${issued.label}" is ready` : "Your key is ready"}
        </h2>
        <p className="mt-1 text-sm font-medium text-warn">
          Store it now - you won't see this key again. The gateway keeps only its hash.
        </p>

        <div className="mt-4 flex items-stretch gap-2">
          <code data-testid="raw-key" className="min-w-0 flex-1 select-all overflow-x-auto rounded-(--radius-control) border border-hairline bg-ground px-3 py-2.5 font-data text-sm text-ink">
            {issued.key}
          </code>
          <Button variant="outline" onClick={copy} className="shrink-0">
            {copied ? <><Check aria-hidden /> Copied</> : <><Copy aria-hidden /> Copy</>}
          </Button>
        </div>

        <div className="mt-4">
          <div className="mb-1 font-data text-[11px] uppercase tracking-[0.05em] text-ink-faint">Ready-to-paste cURL</div>
          <pre className="overflow-x-auto rounded-(--radius-control) border border-hairline bg-surface/70 p-3 font-data text-xs leading-relaxed text-ink">{curl}</pre>
        </div>

        <div className="mt-6 flex items-center justify-between">
          <Button variant="ghost" size="sm" onClick={onDone}>I've stored it</Button>
          <Button onClick={() => onTest(issued.key)}>Send a test request -&gt;</Button>
        </div>
      </div>
    </AuroraWash>
  );
}
