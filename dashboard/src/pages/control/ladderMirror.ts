import type { Model, Provider } from "@/lib/registry";

/**
 * The fallback ladder's registry mirror: "if this provider dies right now, who could serve?"
 *
 * <h2>What this is, and pointedly is not</h2>
 *
 * <p>The seven-rung {@code FallbackLadder} is the most sophisticated thing in the gateway and
 * completely invisible until an outage exercises it. This mirror lets an operator pull the plug
 * hypothetically - mark a provider down, watch who remains, rung by rung.
 *
 * <p>It mirrors the rungs the REGISTRY can answer, and refuses the rest by name:
 * <ul>
 *   <li><b>Rung 1 - the same model, other deployments:</b> registry rows sharing the model id.</li>
 *   <li><b>Rung 1.5 - the explicit chain:</b> {@code fallback_model} followed transitively,
 *       cycle-guarded, exactly as the ladder's own javadoc describes ("operator intent beats the
 *       heuristics, but trying the exact requested model everywhere comes first").</li>
 *   <li><b>Rung 2 - the same family:</b> rows sharing the registry's {@code family} column,
 *       minus anything an earlier rung already listed.</li>
 *   <li><b>Rungs 3-5 - tier and the tier chain:</b> NOT mirrored. The tier attribute and the
 *       escalation/downgrade group chain are not on this wire, and a rung derived from a guessed
 *       tier would be a confident wrong answer about the recovery path - the worst place to have
 *       one.</li>
 * </ul>
 *
 * <p>And the two truths no client can hold, named on every rendering of this: the engine also
 * filters every rung by the CALLER'S allow set and by LIVE breaker/cooldown state, re-derived per
 * hop. This mirror sees neither. It answers "who stands in the registry", never "who will serve" -
 * which is why the summary says "the ladder reaches rung N" and not "rung N serves". The version
 * that cannot be wrong is the server-side explain endpoint, and it is the standing Phase 3 ask.
 */

export interface RungEntry {
  provider: string;
  model: string;
  /** enabled in the registry - a disabled row is listed and struck, never hidden. */
  enabled: boolean;
  /** felled by the reader's hypothesis, not by anything real. */
  hypotheticallyDown: boolean;
}

export interface Rung {
  /** "1" | "1.5" | "2" - the ladder's own numbering, kept verbatim (1.5 is the explicit chain). */
  label: string;
  name: string;
  entries: RungEntry[];
}

export interface MirrorResult {
  rungs: Rung[];
  /** The first rung with a standing (enabled, not-downed) entry; null = nothing stands. */
  reachesRung: string | null;
  /** True when every deployment in every mirrored rung is down or disabled. */
  exhausted: boolean;
}

const standing = (e: RungEntry) => e.enabled && !e.hypotheticallyDown;

/**
 * Mirror the ladder for one model id, under a hypothesis about which providers are down.
 */
export function mirrorLadder(
  modelId: string,
  models: Model[],
  providers: Provider[],
  downProviders: Set<string>,
): MirrorResult {
  const providerEnabled = new Map(providers.map((p) => [p.name, p.enabled]));
  const entry = (m: Model): RungEntry => ({
    provider: m.provider_name,
    model: m.model_id,
    // a row is standing only if both the row AND its provider are enabled
    enabled: m.enabled && (providerEnabled.get(m.provider_name) ?? true),
    hypotheticallyDown: downProviders.has(m.provider_name),
  });

  const rows = (id: string) => models.filter((m) => m.model_id === id);
  const primary = rows(modelId);

  // rung 1: every deployment of the asked-for model
  const rung1: Rung = { label: "1", name: "the same model, elsewhere", entries: primary.map(entry) };

  // rung 1.5: the explicit fallback chain, transitively, cycle-guarded
  const chainIds: string[] = [];
  const seen = new Set<string>([modelId]);
  let cursor = primary.map((m) => m.fallback_model).find((f) => f != null) ?? null;
  while (cursor && !seen.has(cursor)) {
    seen.add(cursor);
    chainIds.push(cursor);
    cursor = rows(cursor).map((m) => m.fallback_model).find((f) => f != null) ?? null;
  }
  const rung15: Rung = {
    label: "1.5", name: "the chain you declared",
    entries: chainIds.flatMap((id) => rows(id).map(entry)),
  };

  // rung 2: same family, minus everything already listed
  const family = primary.find((m) => m.family != null)?.family ?? null;
  const listed = new Set([modelId, ...chainIds]);
  const rung2: Rung = {
    label: "2", name: family ? `the ${family} family` : "the same family",
    entries: family
      ? models.filter((m) => m.family === family && !listed.has(m.model_id)).map(entry)
      : [],
  };

  const rungs = [rung1, rung15, rung2];
  const reaches = rungs.find((r) => r.entries.some(standing));
  return {
    rungs,
    reachesRung: reaches?.label ?? null,
    exhausted: !reaches,
  };
}

/** The model ids an operator can ask about - deduped, the registry's own names. */
export function mirrorableModels(models: Model[]): string[] {
  return [...new Set(models.map((m) => m.model_id))].sort();
}
