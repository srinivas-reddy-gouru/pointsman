import { CatalogPicker } from "@/components/workspace/CatalogPicker";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useRegistryPage } from "@/lib/useRegistryPage";
import { providers as providerApi } from "@/lib/registry";
import { SearchableSelect } from "@/components/workspace/SearchableSelect";
import { useMemo, useState } from "react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { Unplug } from "lucide-react";
import { cn } from "@/lib/utils";
import { ApiError } from "@/lib/api";
import { control, type ExplainEntry, type RoutingExplainResponse } from "@/lib/control";
import type { Model, Provider } from "@/lib/registry";
import { mirrorableModels, mirrorLadder } from "@/pages/control/ladderMirror";

/**
 * Pull the plug before reality does - the ladder what-if, in the canvas's Provider drawer.
 *
 * <p>Phase 3 FE: the panel now asks the ENGINE first. GET /admin/routing/explain walks the
 * ladder's own rung derivation with live breaker and cooldown reads, composes the hypothesis
 * server-side, and includes the tier rungs the registry mirror refuses to guess. When the
 * gateway serves it, every verdict on screen is the server's - `standing` is rendered, never
 * recomputed, and the breaker/cooldown flags are annotations of the same wire.
 *
 * <p>When the gateway does NOT serve it (404 - a build predating the seam), the panel falls
 * back to the registry mirror exactly as it shipped, labeled as the mirror, with the mirror's
 * own honesty caveat. The two sources never blend: one query, one answer, one label saying
 * which is on screen. Nothing real changes in either mode and nothing is dispatched.
 */
export default function LadderWhatIf({ providers, models, remote = false }: {
  providers: Provider[]; models: Model[]; remote?: boolean;
}) {
  const providerPage = useRegistryPage("ladder-providers", providerApi.page, remote);
  const shownProviders = remote ? providerPage.visible : providers;
  const ids = useMemo(() => mirrorableModels(models), [models]);
  const [modelId, setModelId] = useState<string>(ids[0] ?? "");
  const [down, setDown] = useState<Set<string>>(new Set());

  const downSorted = useMemo(() => [...down].sort(), [down]);
  const explainQ = useQuery({
    queryKey: ["routing-explain", modelId, downSorted],
    queryFn: () => control.routingExplain(modelId, downSorted),
    enabled: modelId !== "",
    retry: false,
    placeholderData: keepPreviousData,
  });
  const explainAbsent = explainQ.error instanceof ApiError && explainQ.error.status === 404;
  const mirrorMode = !remote && explainQ.error != null;   // 404 or any failure: fall back, labeled

  const mirror = useMemo(
    () => (mirrorMode && modelId ? mirrorLadder(modelId, models, providers, down) : null),
    [mirrorMode, modelId, models, providers, down],
  );

  if (!remote && ids.length === 0) {
    return <p className="text-[12px] text-ink-soft">No models in the registry - nothing to walk a ladder for.</p>;
  }

  return (
    <div data-testid="ladder-whatif">
      <div className="flex flex-wrap items-center gap-2">
        <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">If they die, who could serve</span>
        {remote ? <CatalogPicker context={{}} label="Ladder model" value={modelId} onChange={setModelId} /> : (<SearchableSelect label="Ladder model" testId="whatif-model" value={modelId}
          onChange={setModelId} options={ids.map(id => ({ value: id, label: id }))} />)}
        {explainQ.data && !mirrorMode && (
          <span data-testid="whatif-source-engine"
            className="rounded-full bg-primary-wash px-2 py-0.5 text-[10px] font-medium text-primary-deep">
            the engine answered - live breaker state, tier rungs included
          </span>
        )}
        {mirrorMode && (
          <span data-testid="whatif-source-mirror"
            className="rounded-full bg-surface px-2 py-0.5 text-[10px] font-medium text-ink-faint">
            registry mirror
          </span>
        )}
      </div>

      {remote && <CollectionBrowser collection={providerPage} label="hypothetical providers" />}
      {remote && explainQ.isError && <p role="alert" className="text-xs">Could not explain this ladder. A partial registry page cannot provide a complete fallback mirror.</p>}
      {remote && down.size > 0 && <p className="break-all text-xs">Hypothetically down across all pages: {[...down].join(", ")}</p>}
      <div className="mt-2.5 flex flex-wrap gap-1.5">
        {shownProviders.map((p) => {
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

      {explainQ.data && !mirrorMode && <EngineLadder res={explainQ.data} />}

      {mirror && (
        <>
          <div className="mt-3 space-y-1.5">
            {mirror.rungs.map((rung) => (
              <div key={rung.label} data-testid={`whatif-rung-${rung.label}`}
                className={cn("rounded-(--radius-control) border px-3 py-2",
                  mirror.reachesRung === rung.label
                    ? "border-ok/40 bg-ok/[0.04]" : "border-hairline")}>
                <div className="flex flex-wrap items-baseline gap-x-2">
                  <span className="font-data text-[10.5px] text-ink-faint">rung {rung.label}</span>
                  <span className="text-[12px] font-medium text-ink">{rung.name}</span>
                  {mirror.reachesRung === rung.label && (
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

          {mirror.exhausted && (
            <p data-testid="whatif-exhausted"
              className="mt-2 rounded-(--radius-control) bg-danger/[0.06] px-3 py-2 text-[12px] text-danger">
              Nothing stands in any mirrored rung under this hypothesis - callers asking for{" "}
              <span className="font-data">{modelId}</span> would ride on the tier rungs, or fail.
            </p>
          )}

          <p className="mt-2.5 max-w-[80ch] text-[11px] leading-relaxed text-ink-faint" data-testid="whatif-honesty">
            A registry mirror, not a promise.{" "}
            {explainAbsent
              ? "This gateway does not serve the explain endpoint yet (it ships with the Phase 3 backend seams), so the panel shows what the registry alone can answer. "
              : "The engine's explain failed just now, so the panel shows what the registry alone can answer. "}
            The engine also filters every rung by the caller's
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

/**
 * The engine's answer, rendered - every flag is the server's. `standing` decides the strike,
 * and the breaker/cooldown/hypothesis flags annotate WHY; the panel composes nothing.
 */
function EngineLadder({ res }: { res: RoutingExplainResponse }) {
  return (
    <>
      <div className="mt-3 space-y-1.5">
        {res.rungs.map((rung) => (
          <div key={rung.label} data-testid={`whatif-rung-${rung.label}`}
            className={cn("rounded-(--radius-control) border px-3 py-2",
              res.reaches_rung === rung.label ? "border-ok/40 bg-ok/[0.04]" : "border-hairline",
              !rung.allowed && "opacity-70")}>
            <div className="flex flex-wrap items-baseline gap-x-2">
              <span className="font-data text-[10.5px] text-ink-faint">rung {rung.label}</span>
              <span className="text-[12px] font-medium text-ink">{rung.name}</span>
              {!rung.allowed && (
                <span data-testid={`whatif-rung-${rung.label}-forbidden`}
                  className="rounded-full bg-surface px-1.5 py-0.5 text-[10px] font-medium text-ink-faint">
                  switched off in gateway config
                </span>
              )}
              {res.reaches_rung === rung.label && (
                <span className="rounded-full bg-ok/12 px-1.5 py-0.5 text-[10px] font-medium text-[#0c7a5c]">
                  the ladder reaches here
                </span>
              )}
            </div>
            {rung.entries.length === 0 ? (
              <p className="mt-0.5 text-[11.5px] text-ink-faint">
                {rung.label === "1.5" ? "no fallback_model declared - this rung is empty and skipped" : "nothing the engine would try"}
              </p>
            ) : (
              <ul className="mt-1 flex flex-wrap gap-x-4 gap-y-0.5">
                {rung.entries.map((e) => (
                  <li key={e.deployment} data-testid={`whatif-entry-${e.deployment}`}
                    className={cn("font-data text-[11.5px]",
                      e.standing ? "text-ink-soft" : "text-danger line-through")}>
                    {e.provider} / {e.model}
                    <EntryNote e={e} />
                  </li>
                ))}
              </ul>
            )}
          </div>
        ))}
      </div>

      {res.exhausted && (
        <p data-testid="whatif-exhausted"
          className="mt-2 rounded-(--radius-control) bg-danger/[0.06] px-3 py-2 text-[12px] text-danger">
          The engine reaches no rung under this hypothesis - callers asking for{" "}
          <span className="font-data">{res.model}</span> would be refused with the structured 503.
        </p>
      )}

      <p className="mt-2.5 max-w-[80ch] text-[11px] leading-relaxed text-ink-faint" data-testid="whatif-honesty">
        The engine's own derivation: the same rung walk and the same live breaker and cooldown
        reads the request path makes, with your hypothesis applied by the server - nothing real
        changes and nothing is dispatched. Evaluated for the serviceable view; a specific key's
        allow set may be narrower.
      </p>
    </>
  );
}

/** Why an entry is struck, in the wire's own words - shown only when there is a reason. */
function EntryNote({ e }: { e: ExplainEntry }) {
  const notes: string[] = [];
  if (e.hypothetically_down) notes.push("downed by you");
  if (e.breaker === "OPEN" || e.breaker === "FORCED_OPEN") notes.push("breaker open");
  else if (e.breaker === "HALF_OPEN") notes.push("breaker half-open");
  if (e.on_cooldown) notes.push("cooling down");
  if (notes.length === 0) return null;
  return <span className="ml-1 text-[10px] no-underline">({notes.join(", ")})</span>;
}
