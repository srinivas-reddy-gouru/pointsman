import { useMemo, useState } from "react";
import { Unplug } from "lucide-react";
import { cn } from "@/lib/utils";
import type { Model, Provider } from "@/lib/registry";
import { mirrorableModels, mirrorLadder } from "@/pages/control/ladderMirror";

/**
 * Pull the plug before reality does - the ladder mirror's UI, in the canvas's Provider drawer.
 *
 * <p>Click a provider to hypothetically down it; the rungs re-derive. Nothing real changes and
 * nothing is sent - the hypothesis lives in this panel and dies with it. See
 * {@code ladderMirror.ts} for exactly which rungs the registry can answer and which truths
 * (the caller's allow set, live breaker state) only the engine holds.
 */
export default function LadderWhatIf({ providers, models }: {
  providers: Provider[]; models: Model[];
}) {
  const ids = useMemo(() => mirrorableModels(models), [models]);
  const [modelId, setModelId] = useState<string>(ids[0] ?? "");
  const [down, setDown] = useState<Set<string>>(new Set());

  const result = useMemo(
    () => (modelId ? mirrorLadder(modelId, models, providers, down) : null),
    [modelId, models, providers, down],
  );

  if (ids.length === 0) {
    return <p className="text-[12px] text-ink-soft">No models in the registry - nothing to walk a ladder for.</p>;
  }

  return (
    <div data-testid="ladder-whatif">
      <div className="flex flex-wrap items-center gap-2">
        <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">If they die, who could serve</span>
        <select data-testid="whatif-model" value={modelId} onChange={(e) => setModelId(e.target.value)}
          className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
          {ids.map((id) => <option key={id} value={id}>{id}</option>)}
        </select>
      </div>

      <div className="mt-2.5 flex flex-wrap gap-1.5">
        {providers.map((p) => {
          const isDown = down.has(p.name);
          return (
            <button key={p.id} type="button" data-testid={`whatif-provider-${p.name}`}
              aria-pressed={isDown}
              onClick={() => setDown((d) => {
                const next = new Set(d);
                if (next.has(p.name)) next.delete(p.name); else next.add(p.name);
                return next;
              })}
              className={cn("inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-[11.5px] font-medium transition-colors",
                isDown ? "border-danger/45 bg-danger/[0.06] text-danger"
                  : "border-hairline bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
              <span aria-hidden className={cn("size-1.5 rounded-full", isDown ? "bg-danger" : "bg-ok")} />
              {p.name}
              {isDown && <Unplug aria-hidden className="size-3" />}
            </button>
          );
        })}
        <span className="self-center text-[10.5px] text-ink-faint">click a provider to hypothetically down it</span>
      </div>

      {result && (
        <>
          <div className="mt-3 space-y-1.5">
            {result.rungs.map((rung) => (
              <div key={rung.label} data-testid={`whatif-rung-${rung.label}`}
                className={cn("rounded-(--radius-control) border px-3 py-2",
                  result.reachesRung === rung.label
                    ? "border-ok/40 bg-ok/[0.04]" : "border-hairline")}>
                <div className="flex flex-wrap items-baseline gap-x-2">
                  <span className="font-data text-[10.5px] text-ink-faint">rung {rung.label}</span>
                  <span className="text-[12px] font-medium text-ink">{rung.name}</span>
                  {result.reachesRung === rung.label && (
                    <span className="rounded-full bg-ok/12 px-1.5 py-0.5 text-[10px] font-medium text-[#0c7a5c]">
                      the ladder reaches here
                    </span>
                  )}
                </div>
                {rung.entries.length === 0 ? (
                  <p className="mt-0.5 text-[11.5px] text-ink-faint">
                    {rung.label === "1.5" ? "no fallback_model declared - this rung is empty and skipped" : "nothing in the registry"}
                  </p>
                ) : (
                  <ul className="mt-1 flex flex-wrap gap-x-4 gap-y-0.5">
                    {rung.entries.map((e, i) => (
                      <li key={i} className={cn("font-data text-[11.5px]",
                        e.hypotheticallyDown ? "text-danger line-through"
                          : e.enabled ? "text-ink-soft" : "text-ink-faint line-through")}>
                        {e.provider} / {e.model}
                        {!e.enabled && !e.hypotheticallyDown && <span className="ml-1 no-underline">(disabled)</span>}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            ))}
          </div>

          {result.exhausted && (
            <p data-testid="whatif-exhausted"
              className="mt-2 rounded-(--radius-control) bg-danger/[0.06] px-3 py-2 text-[12px] text-danger">
              Nothing stands in any mirrored rung under this hypothesis - callers asking for{" "}
              <span className="font-data">{modelId}</span> would ride on the tier rungs, or fail.
            </p>
          )}

          <p className="mt-2.5 max-w-[80ch] text-[11px] leading-relaxed text-ink-faint" data-testid="whatif-honesty">
            A registry mirror, not a promise. The engine also filters every rung by the caller's
            allow set and by live breaker state, re-derived per hop - neither is visible here. The
            tier rungs (3-5) are not mirrored at all: the tier attribute and the tier group chain
            are not on this wire, and a guessed recovery path is the worst kind of wrong. Nothing
            here changes anything real.
          </p>
        </>
      )}
    </div>
  );
}
