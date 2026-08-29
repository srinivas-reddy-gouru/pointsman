import type { ConfigEntry, GroupValue } from "@/lib/control";

/**
 * The routing walkthrough's engine: given the live configuration and a made-up request, work out
 * what the rules on this page say would happen to it, and explain each step in words.
 *
 * <p><b>This traces configuration. It sends nothing.</b> No request is made, no provider is called,
 * and the answer is what the CONFIG implies, not what a live gateway did. That distinction is
 * stated on the page too, because a walkthrough that reads like a live trace is a lie a newcomer
 * has no way to catch.
 *
 * <p><b>What it deliberately will not guess.</b> Group conditions are SpEL, evaluated server-side
 * against the real request. The subset this can evaluate honestly is the equality form
 * {@code #headers['X-Name'] == 'value'}; anything else is reported as "cannot be checked here"
 * rather than assumed true or false. Same for the strategies that read live measurements - a
 * latency-based or least-busy choice depends on numbers that exist only in the running engine, so
 * the walkthrough names the rule and refuses to invent a winner.
 */

export interface SimRequest {
  /** The model the caller asked for. Empty string = the caller named no model at all. */
  model: string;
  /** Header values the pretend request carries, keyed by header name. */
  headers: Record<string, string>;
}

export type StepStatus = "ok" | "warn" | "stop" | "unknown";

export interface SimStep {
  stage: number;
  title: string;
  /** The outcome in one plain sentence. */
  outcome: string;
  /** Why, in the page's own terms. */
  because: string;
  status: StepStatus;
  /** Optional per-option detail: which group matched and which did not, or the candidate list. */
  detail?: { label: string; note: string; picked?: boolean }[];
}

export interface SimResult {
  steps: SimStep[];
  /** True when the walkthrough could name a single served candidate. */
  settled: boolean;
}

/** A group entry flattened into something easier to reason about. */
export interface ParsedGroup {
  name: string;
  value: GroupValue;
}

export function parseGroups(entries: ConfigEntry[]): ParsedGroup[] {
  return entries
    .filter((e) => e.key.startsWith("pointsman.routing.groups."))
    .map((e) => ({ name: e.key.replace("pointsman.routing.groups.", ""), value: e.value as GroupValue }));
}

/** `#headers['X-Priority'] == 'high'` - the one SpEL shape this can evaluate without guessing. */
const HEADER_EQ = /^\s*#headers\[\s*'([^']+)'\s*\]\s*==\s*'([^']*)'\s*$/;

export interface ConditionProbe {
  /** The header the condition tests, when it is the equality form. */
  header: string;
  /** The value it tests for. */
  equals: string;
}

/** The distinct headers the configured conditions actually test, so the page can offer toggles. */
export function probeableHeaders(groups: ParsedGroup[]): ConditionProbe[] {
  const seen = new Map<string, ConditionProbe>();
  for (const g of groups) {
    const m = g.value.when?.match(HEADER_EQ);
    if (m) seen.set(`${m[1]}=${m[2]}`, { header: m[1], equals: m[2] });
  }
  return [...seen.values()];
}

type Match = { matched: boolean; why: string } | { matched: null; why: string };

function evaluate(when: string | null, headers: Record<string, string>): Match {
  if (!when || when.trim() === "") {
    return { matched: true, why: "it has no condition, so it applies to everything that reaches this stage" };
  }
  const m = when.match(HEADER_EQ);
  if (!m) {
    return { matched: null, why: `its condition (${when}) is not one this page can check - the engine evaluates it against the real request` };
  }
  const [, header, expected] = m;
  const actual = headers[header];
  if (actual === expected) {
    return { matched: true, why: `the request carries ${header}: ${expected}` };
  }
  return {
    matched: false,
    why: actual == null
      ? `the request carries no ${header} header`
      : `the request carries ${header}: ${actual}, not ${expected}`,
  };
}

/** Strategies whose pick depends on live measurement, which a config walkthrough cannot have. */
const MEASURED = new Set(["latency-based", "least-busy", "rate-limit-aware", "cost-based"]);
const LEARNING = new Set(["bandit", "lints"]);

/**
 * Walks the configuration for one pretend request.
 *
 * @param entries the routing block from GET /admin/control/effective, verbatim
 * @param req     the request the reader has assembled on the page
 */
export function simulate(entries: ConfigEntry[], req: SimRequest): SimResult {
  const byKey = new Map(entries.map((e) => [e.key, e]));
  const groups = parseGroups(entries);
  const steps: SimStep[] = [];

  const defaultStrategy = String(byKey.get("pointsman.routing.default-strategy")?.value ?? "weighted-random");
  const smart = byKey.get("pointsman.routing.smart-routing-enabled")?.value === true;
  const unknownRule = String(byKey.get("pointsman.resolution.unknown-model")?.value ?? "reject");
  const maxAttempts = Number(byKey.get("pointsman.fallback.max-attempts")?.value ?? 3);
  const tierUp = byKey.get("pointsman.fallback.allow-tier-up")?.value === true;

  // The only model names this page can see are the ones groups mention. That is NOT the registry -
  // the registry lives under Connect and is not fetched here. So when there is nothing to check
  // against, the walkthrough must not claim a name is unknown: it would report "reject" for a model
  // that routes perfectly well. It says it cannot verify instead.
  const known = new Set(groups.flatMap((g) => g.value.candidates.map((c) => c.model)));
  const canCheckNames = known.size > 0;

  // ── stage 1: what did the caller ask for? ────────────────────────────────────
  if (req.model.trim() === "") {
    if (smart) {
      steps.push({
        stage: 1, status: "ok",
        title: "Work out which model was asked for",
        outcome: "No model was named, so Pointsman picks one by tier.",
        because: "Smart routing is switched on, so a request that names no model is sorted by how much work it looks like, rather than being turned away.",
      });
    } else {
      steps.push({
        stage: 1, status: "stop",
        title: "Work out which model was asked for",
        outcome: "The request is turned away.",
        because: "It named no model, and smart routing is switched off - so there is nothing to route and nothing to guess with.",
      });
      return { steps, settled: false };
    }
  } else if (canCheckNames && !known.has(req.model)) {
    const rejects = unknownRule === "reject";
    steps.push({
      stage: 1, status: rejects ? "stop" : "warn",
      title: "Work out which model was asked for",
      outcome: rejects
        ? `"${req.model}" is not a name Pointsman knows, so the request is turned away.`
        : `"${req.model}" is not a name Pointsman knows, so the "${unknownRule}" rule takes over.`,
      because: `Unknown model names are handled by the unknown-model setting, which is "${unknownRule}".`,
    });
    if (rejects) return { steps, settled: false };
  } else if (!canCheckNames) {
    steps.push({
      stage: 1, status: "unknown",
      title: "Work out which model was asked for",
      outcome: `The caller asked for "${req.model}".`,
      because: "Whether that name is registered is not something this page can check - the list of "
        + "models lives under Connect. If it is not registered, the unknown-model setting decides "
        + `what happens, and it is currently "${unknownRule}".`,
    });
  } else {
    steps.push({
      stage: 1, status: "ok",
      title: "Work out which model was asked for",
      outcome: `The caller asked for "${req.model}", and it is one of the models your groups name.`,
      because: "A name is matched against the registry directly, or through any nickname you gave it.",
    });
  }

  // ── stage 2: which group takes it? ───────────────────────────────────────────
  const detail: SimStep["detail"] = [];
  let chosen: ParsedGroup | null = null;
  let uncheckable = false;

  for (const g of groups) {
    const verdict = evaluate(g.value.when, req.headers);
    const alreadyTaken = chosen !== null;
    if (verdict.matched === null) uncheckable = true;
    const picked = !alreadyTaken && verdict.matched === true;
    if (picked) chosen = g;
    detail.push({
      label: g.name,
      picked,
      note: alreadyTaken && verdict.matched === true
        ? `would also match (${verdict.why}), but an earlier group already took this request`
        : verdict.matched === null
          ? `cannot be checked here: ${verdict.why}`
          : verdict.matched
            ? `matches: ${verdict.why}`
            : `does not match: ${verdict.why}`,
    });
  }

  if (groups.length === 0) {
    steps.push({
      stage: 2, status: "ok",
      title: "Gather the models that could answer it",
      outcome: "There is only ever one option: the model that was asked for.",
      because: "No groups are set up, so there is never a shortlist to choose from and the next stage has nothing to do.",
    });
  } else if (chosen) {
    const names = chosen.value.candidates.map((c) => `${c.provider} / ${c.model}`).join(", ");
    steps.push({
      stage: 2, status: uncheckable ? "warn" : "ok",
      title: "Gather the models that could answer it",
      outcome: `The "${chosen.name}" group takes it, putting ${chosen.value.candidates.length} model${chosen.value.candidates.length === 1 ? "" : "s"} on the shortlist: ${names}.`,
      because: "Groups are checked in order and the first one whose condition fits takes the request. Anything unhealthy or resting after failures is dropped from the shortlist before the next stage.",
      detail,
    });
  } else {
    steps.push({
      stage: 2, status: uncheckable ? "warn" : "ok",
      title: "Gather the models that could answer it",
      outcome: "No group takes it, so the shortlist is just the model that was asked for.",
      because: "When no group's condition fits, the request goes straight to the model it named. There is nothing to choose between, so the next stage has no work to do.",
      detail,
    });
  }

  // ── stage 3: who serves it? ──────────────────────────────────────────────────
  const strategy = chosen?.value.strategy ?? defaultStrategy;
  const candidates = chosen?.value.candidates ?? [];

  if (!chosen || candidates.length <= 1) {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "Nothing to pick - there is only one option.",
      because: "Picking only happens when a group put more than one model on the shortlist.",
    });
  } else if (strategy === "weighted-random") {
    const total = candidates.reduce((s, c) => s + (c.weight ?? 1), 0);
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: `One is drawn at random, but not evenly - the weights decide how often each one wins.`,
      because: `The "${chosen.name}" group uses weighted-random${chosen.value.strategy ? "" : " (the default, because this group names no strategy of its own)"}. Run the same request a thousand times and the split settles near these shares.`,
      detail: candidates.map((c) => ({
        label: `${c.provider} / ${c.model}`,
        note: `about ${Math.round(((c.weight ?? 1) / total) * 100)}% of the time`,
      })),
    });
  } else if (strategy === "priority") {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: `Always the first on the list: ${candidates[0].provider} / ${candidates[0].model}.`,
      because: "The priority strategy never varies. The others are only ever reached if this one fails.",
      detail: candidates.map((c, i) => ({
        label: `${c.provider} / ${c.model}`,
        picked: i === 0,
        note: i === 0 ? "first choice, every time" : "only if the ones above it fail",
      })),
    });
  } else if (strategy === "round-robin") {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "Each request goes to the next model in turn, round and round.",
      because: "Round-robin shares work out evenly by counting, not by chance - so which one YOUR request gets depends on how many came before it.",
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "takes its turn in rotation" })),
    });
  } else if (strategy === "random") {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "One is picked completely at random, with no preference.",
      because: "The random strategy treats every model on the shortlist as equally good.",
      detail: candidates.map((c) => ({
        label: `${c.provider} / ${c.model}`,
        note: `${Math.round(100 / candidates.length)}% of the time`,
      })),
    });
  } else if (MEASURED.has(strategy)) {
    const what = strategy === "cost-based" ? "the cheapest one right now"
      : strategy === "latency-based" ? "whichever has been answering fastest lately"
      : strategy === "least-busy" ? "whichever has the fewest requests in flight"
      : "whichever has the most room left before it hits its rate limit";
    steps.push({
      stage: 3, status: "unknown",
      title: "Pick one of them",
      outcome: `Whichever is ${what}.`,
      because: `The "${strategy}" strategy reads a live measurement that only exists inside the running gateway, so this walkthrough can tell you the rule but not the winner.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "in the running" })),
    });
  } else if (LEARNING.has(strategy)) {
    steps.push({
      stage: 3, status: "unknown",
      title: "Pick one of them",
      outcome: "Whichever the router currently believes scores best - and sometimes deliberately not.",
      because: `The "${strategy}" strategy learns from how past calls actually turned out. It usually picks its current favourite, and now and then tries another on purpose so it never stops noticing a model that has quietly got better or worse. What it believes right now is on Observe > Belief state.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "an arm the router is learning about" })),
    });
  } else {
    steps.push({
      stage: 3, status: "warn",
      title: "Pick one of them",
      outcome: `The group asks for "${strategy}", which is not a strategy Pointsman has.`,
      because: "An unrecognised name falls back to the default strategy rather than failing, so traffic still flows - but not by the rule written down here.",
    });
  }

  // ── stage 4: what if it fails? ───────────────────────────────────────────────
  steps.push({
    stage: 4, status: "ok",
    title: "Try someone else if that fails",
    outcome: `Pointsman tries up to ${maxAttempts} time${maxAttempts === 1 ? "" : "s"} in total before giving up.`,
    because: `It works down a fixed list of substitutes: the same model somewhere else first, then any chain you declared yourself, then close relatives, then the same price bracket.${tierUp ? " It is allowed to reach for a pricier model if it must." : " It will not reach for a pricier model - that is switched off."} It re-checks who is healthy at every step, so it never retries into something that has just gone down.`,
  });

  return { steps, settled: true };
}
