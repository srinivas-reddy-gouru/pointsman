import type { ConfigEntry } from "@/lib/control";

/**
 * THE ONE strategy catalog the dashboard reads - descriptions, the rehearsal's dropdown and the
 * walkthrough's branches all come from here.
 *
 * <p>Why one and not three. This page used to keep three hand-typed lists of strategy names
 * (the descriptions, the rehearsal options, the simulator's "measured" and "learning" sets) and
 * none of them knew `jev`; one did not know `lints` either. So the walkthrough told an operator
 * whose group used a real, wired strategy that it was "not a rule Pointsman has". Two lists with
 * nothing making them agree is how the backend's own routing.yml drifted from its registry, and
 * the fix is the same shape: one list, and a contract check against the other side. The Java
 * test {@code StrategyCatalogContractTest} reads THIS file and asserts its names equal
 * {@code RoutingStrategies.canonicalNames()} - add a strategy on one side without the other and
 * the build is red.
 *
 * <p>Names are the BEAN names the registry resolves ({@code cost-based}, not the yaml alias
 * {@code cost}). Counts are never hardcoded: the page derives "see all N rules" from this array.
 */

export type StrategyKind = "fixed" | "chance" | "measured" | "learning" | "external" | "guarded";

/** One routing strategy, in the words an operator needs rather than the algorithm's name. */
export interface StrategyDoc {
  name: string;
  /** What it does, said to someone who does not know the algorithm. */
  summary: string;
  /** The situation it is the right answer to. */
  useWhen: string;
  kind: StrategyKind;
}

export const STRATEGY_KIND_COPY: Record<StrategyKind, string> = {
  fixed: "Always makes the same choice. Predictable, and tells you nothing about the options you never tried.",
  chance: "Rolls a dice. The spread is what later lets you compare the options fairly.",
  measured: "Checks a number right now and picks on it. Reacts quickly; remembers nothing.",
  learning: "Remembers how past answers turned out and picks accordingly.",
  external: "Asks a separate classifier what kind of work the request is, then applies a ranking you wrote. "
    + "It can only choose among models the shortlist already allows; when it cannot say, the first model takes it.",
  guarded: "Only serves models that passed a quality evaluation you ran for this kind of task, cheapest first. "
    + "Without that evidence it serves the baseline you named, and says so on every response.",
};

export const STRATEGY_CATALOG: StrategyDoc[] = [
  { name: "priority", kind: "fixed",
    summary: "Always uses the first model on the list. The others are spares.",
    useWhen: "You have a clear favourite and want the rest held strictly in reserve." },
  { name: "round-robin", kind: "fixed",
    summary: "Takes each model in turn, over and over - first, second, third, back to first.",
    useWhen: "The models are interchangeable and you want the work shared out evenly." },
  { name: "weighted-random", kind: "chance",
    summary: "Picks at random, but loaded: a model with weight 7 wins about seven times as often as one with weight 1.",
    useWhen: "Splitting traffic on purpose - trying a new model on 10% of requests, for example. This is the usual default." },
  { name: "random", kind: "chance",
    summary: "Picks at random with no favourites at all.",
    useWhen: "You want the work spread out and genuinely have no preference." },
  { name: "cost-based", kind: "measured",
    summary: "Always uses whichever model is cheapest, going by the price you recorded for it.",
    useWhen: "Money matters more than anything else and the models are close enough in quality." },
  { name: "latency-based", kind: "measured",
    summary: "Uses whichever model has been answering fastest recently, with a little hysteresis so it does not flip-flop.",
    useWhen: "Speed matters most and your providers get slower and faster through the day." },
  { name: "least-busy", kind: "measured",
    summary: "Uses whichever model has the fewest requests still waiting on it.",
    useWhen: "You want traffic to drain away from something that has stalled, without being told to." },
  { name: "rate-limit-aware", kind: "measured",
    summary: "Uses whichever provider has the most quota left before it starts refusing you.",
    useWhen: "You are close to your providers' limits and want to spend the headroom you actually have." },
  { name: "bandit", kind: "learning",
    summary: "Learns which model gives better answers for this kind of work, and gradually sends more traffic there - while still trying the others now and then so it notices if things change.",
    useWhen: "You do not know which model is best and would rather find out from real results than guess." },
  { name: "lints", kind: "learning",
    summary: "Like bandit, but it can also learn that the best model DEPENDS on the request - long ones go one way, short ones another.",
    useWhen: "You suspect the right answer genuinely differs request by request. Opt in per group." },
  { name: "jev", kind: "external",
    summary: "Sends the conversation to an outside classifier that names the kind of work (code, summary, extraction, reasoning, "
      + "knowledge, chat), then uses the ranking you wrote for that kind - within the models already on the shortlist. "
      + "If it cannot say, or the request declares tools, the first model takes it.",
    useWhen: "You already know which of your models is best for each kind of work and want that applied per request. "
      + "Switched off by default; turning it on exports accepted conversation text to the classifier for the tenants you list." },
  { name: "quality-guarded", kind: "guarded",
    summary: "Picks the cheapest model that is QUALIFIED for this task - one that passed an evaluation you registered, with "
      + "evidence that has not expired - and otherwise the baseline model you declared. Fallbacks, conversation stickiness "
      + "and the response cache cannot step outside that set.",
    useWhen: "You want a cheaper model only where you have evidence it is good enough for the task. Experimental and "
      + "switched off by default; it needs a published quality policy, and with none it refuses rather than guess." },
];

export const STRATEGY_NAMES: readonly string[] = STRATEGY_CATALOG.map((s) => s.name);
export const KNOWN_STRATEGIES: ReadonlySet<string> = new Set(STRATEGY_NAMES);

/**
 * The yaml aliases routing.yml documents, and the bean name each resolves to. Legal config - a
 * group configured `strategy: cost` runs cost-based - and the effective read projects the alias as
 * written, so every consumer canonicalizes before it looks a name up. Mirrors
 * RoutingStrategies.ALIASES, pinned by StrategyCatalogContractTest.
 */
export const STRATEGY_ALIASES: Readonly<Record<string, string>> = {
  cost: "cost-based",
  latency: "latency-based",
  usage: "rate-limit-aware",
};

/** The bean name for a configured name: the alias's target, or the name unchanged. */
export function canonicalStrategy(name: string): string {
  return STRATEGY_ALIASES[name] ?? name;
}

export function strategyDoc(name: string | null | undefined): StrategyDoc | undefined {
  return name == null ? undefined : STRATEGY_CATALOG.find((s) => s.name === canonicalStrategy(name));
}

export function strategiesOfKind(kind: StrategyKind): ReadonlySet<string> {
  return new Set(STRATEGY_CATALOG.filter((s) => s.kind === kind).map((s) => s.name));
}

/** Strategies whose pick depends on live measurement, which a config walkthrough cannot have. */
export const MEASURED_STRATEGIES = strategiesOfKind("measured");
export const LEARNING_STRATEGIES = strategiesOfKind("learning");
export const EXTERNAL_STRATEGIES = strategiesOfKind("external");
/** Strategies that must never silently degrade: with no bean behind them the gateway refuses to start. */
export const GUARDED_STRATEGIES = strategiesOfKind("guarded");

/**
 * The task labels a request may carry as an X-Task-Type hint. Mirrors the gateway's hint
 * vocabulary (the classifier's task set minus "unknown", which the door refuses as a hint);
 * pinned against the Java side by StrategyCatalogContractTest.
 */
export const TASK_TYPES: readonly string[] = ["code", "summarize", "extract", "chat", "reasoning", "knowledge"];

// ── runtime availability, from the authenticated effective-config read ──────────────────────

/**
 * What the gateway reported about which names have a bean behind them right now. Absent on an
 * older gateway; the page then falls back to describing a known rule as itself. Never inferred
 * from the name list: "known" and "wired" are different facts, and the difference is exactly the
 * message the operator needs ("switched off" versus "not a rule").
 */
export type StrategyAvailability = Record<string, "registered" | "unregistered">;

export function availabilityFrom(entries: ConfigEntry[]): StrategyAvailability | null {
  const raw = entries.find((e) => e.key === "pointsman.routing.strategy-availability")?.value;
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const out: StrategyAvailability = {};
  for (const [name, state] of Object.entries(raw as Record<string, unknown>)) {
    if (state === "registered" || state === "unregistered") out[name] = state;
  }
  return out;
}

export type StrategyStatus = "registered" | "unregistered" | "unknown-name" | "availability-unknown";

export function strategyStatus(name: string, availability: StrategyAvailability | null): StrategyStatus {
  const canonical = canonicalStrategy(name);
  if (!KNOWN_STRATEGIES.has(canonical)) return "unknown-name";
  if (availability === null) return "availability-unknown";
  return availability[canonical] ?? "availability-unknown";
}

/** The operator's task-to-model ranking, when the gateway projects it (Jev enabled). */
export function taskModelsFrom(entries: ConfigEntry[]): Record<string, string[]> | null {
  const raw = entries.find((e) => e.key === "pointsman.jev.task-models")?.value;
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const out: Record<string, string[]> = {};
  for (const [task, models] of Object.entries(raw as Record<string, unknown>)) {
    if (Array.isArray(models) && models.every((m) => typeof m === "string")) out[task] = models as string[];
  }
  return out;
}

/** The validated X-Task-Type hint a probe carries, or null (absent, or outside the vocabulary). */
export function taskHint(headers: Record<string, string>): string | null {
  const key = Object.keys(headers).find((k) => k.toLowerCase() === "x-task-type");
  if (key === undefined) return null;
  const value = headers[key].trim().toLowerCase();
  return TASK_TYPES.includes(value) ? value : null;
}
