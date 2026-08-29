/**
 * The Routing page's teaching content, kept beside the page rather than inside it.
 *
 * <p>Every string here describes a mechanism that exists in the gateway, and each is traceable to
 * the code that implements it - the strategy classes under {@code routing/strategy}, the rung list
 * in {@code FallbackLadder}'s javadoc, and the entries {@code ControlEffectiveService.routingBlock}
 * actually serves. Nothing here is aspirational: a description that drifts from its implementation
 * is worse than no description, because an operator will act on it.
 */

/** One routing strategy, in the words an operator needs rather than the algorithm's name. */
export interface StrategyDoc {
  /** The value that appears in config, verbatim. */
  name: string;
  /** What it does, in one clause. */
  summary: string;
  /** When an operator should reach for it. */
  useWhen: string;
  /** Deterministic strategies produce no exploration signal; stochastic ones do. */
  kind: "deterministic" | "stochastic" | "measured" | "learning";
}

/**
 * The ten strategies the registry can resolve, from {@code RoutingStrategyRegistry}'s
 * auto-discovered beans. An unknown or absent name falls back to the configured default, so a typo
 * degrades rather than fails - which is also why the page shows the default so prominently.
 */
export const STRATEGIES: StrategyDoc[] = [
  { name: "priority", kind: "deterministic",
    summary: "Always the first candidate; the rest are reached only by the fallback ladder.",
    useWhen: "You have a clear primary and want the others held strictly in reserve." },
  { name: "round-robin", kind: "deterministic",
    summary: "Successive requests to successive candidates, on one shared counter.",
    useWhen: "Candidates are interchangeable and you want an even split with no state." },
  { name: "weighted-random", kind: "stochastic",
    summary: "Random, weighted by each candidate's weight - weight 7 takes about 7x the traffic of weight 1.",
    useWhen: "A/B splits and gradual rollouts. This is the default default." },
  { name: "random", kind: "stochastic",
    summary: "Uniformly random across candidates, with no per-candidate state.",
    useWhen: "You want spread without expressing any preference at all." },
  { name: "cost-based", kind: "measured",
    summary: "Always the cheapest candidate, by the blended input + output price per 1k tokens.",
    useWhen: "Cost dominates and the candidates are close enough in quality not to matter." },
  { name: "latency-based", kind: "measured",
    summary: "The fastest candidate by Peak EWMA, with a configurable buffer zone before it switches.",
    useWhen: "Responsiveness dominates and providers vary through the day." },
  { name: "least-busy", kind: "measured",
    summary: "The candidate with the fewest in-flight requests, read live.",
    useWhen: "You want load to drain away from a stalled deployment on its own." },
  { name: "rate-limit-aware", kind: "measured",
    summary: "The candidate with the most outbound tokens-per-minute headroom left.",
    useWhen: "You are close to provider quotas and want to spend the headroom you have." },
  { name: "bandit", kind: "learning",
    summary: "Thompson sampling over per-arm Beta posteriors, drawn in-process from a polled snapshot.",
    useWhen: "You want the router to learn from outcomes rather than be told the answer." },
  { name: "lints", kind: "learning",
    summary: "Linear Thompson sampling - contextual, so the choice can depend on request features.",
    useWhen: "The best arm genuinely differs by request, not just by workload. Opt-in per group." },
];

export const STRATEGY_KIND_COPY: Record<StrategyDoc["kind"], string> = {
  deterministic: "Same input, same choice. Predictable, but produces no signal about the roads not taken.",
  stochastic: "Spreads traffic by chance. The spread is what makes later comparison possible.",
  measured: "Reads a live measurement and picks on it. Reacts fast; does not remember.",
  learning: "Updates a belief from how past calls actually scored, and samples from it.",
};

/** One rung of the fallback ladder, in order, from FallbackLadder's javadoc. */
export interface RungDoc { label: string; detail: string }

/**
 * The ladder, in the order it is walked. Every rung is re-derived per hop against live breaker and
 * cooldown state, so a deployment that cools between hops is skipped rather than retried.
 */
export const FALLBACK_RUNGS: RungDoc[] = [
  { label: "Retry the same deployment",
    detail: "Resilience4j, inside the provider call. The ladder proper starts after this, so a request is never retried twice by two mechanisms." },
  { label: "The same model, somewhere else",
    detail: "Other deployments of the exact model that was asked for. Trying the requested model everywhere comes before any substitution." },
  { label: "The declared fallback_model chain",
    detail: "The operator's own chain, followed link by link with a cycle guard. Operator intent beats every heuristic below it." },
  { label: "The same family",
    detail: "Another model sharing the registry family column - the nearest substitute that is still a relative." },
  { label: "The same tier",
    detail: "A different family at the same capability tier." },
  { label: "One tier up",
    detail: "Quality-preserving escalation to a pricier tier. Off unless allow-tier-up is set." },
  { label: "One tier down",
    detail: "Last resort, and a deliberate quality drop." },
];

/**
 * The four stages a request passes through. The page is built from this rather than from the config
 * key list, because the key list is the answer to "what is set" and an operator arriving here is
 * asking "what happens".
 */
export interface StageDoc {
  n: number;
  title: string;
  question: string;
  body: string;
  /** Config keys governing this stage, matched against the served entries by exact key. */
  keys: string[];
}

export const STAGES: StageDoc[] = [
  {
    n: 1,
    title: "Resolve the name",
    question: "Which model did the caller actually ask for?",
    body: "The model string on the request is matched against the registry - exact id first, then aliases. "
      + "A name nothing matches is handled by the unknown-model rule below. A request that names no model "
      + "at all is routed by tier instead, when smart routing is on.",
    keys: ["pointsman.resolution.unknown-model", "pointsman.routing.smart-routing-enabled"],
  },
  {
    n: 2,
    title: "Assemble the candidates",
    question: "Which deployments could serve this?",
    body: "If a model group's condition matches, that group's candidate list is the field. If none matches, "
      + "the resolved model's own registry row routes it directly and there is nothing to choose between. "
      + "Candidates are then filtered to those that are healthy and not in cooldown.",
    keys: ["pointsman.routing.provider-limits", "pointsman.routing.cooldown-seconds"],
  },
  {
    n: 3,
    title: "Choose one",
    question: "Which candidate serves this request?",
    body: "The group's strategy decides, or the default strategy when the group names none. This is the only "
      + "stage where the bandit is involved: with a learning strategy the arm is drawn in-process from the "
      + "last polled posterior snapshot, so a policy-service outage cannot block traffic.",
    keys: ["pointsman.routing.default-strategy", "pointsman.bandit.exploration.floor",
      "pointsman.bandit.policy-service-url"],
  },
  {
    n: 4,
    title: "Recover from a failure",
    question: "The call failed. Now what?",
    body: "The fallback ladder walks the rungs below in order, bounded by max-attempts. Each hop is "
      + "re-derived against live circuit-breaker and cooldown state, so it never retries into a deployment "
      + "that has just gone down.",
    keys: ["pointsman.fallback.max-attempts", "pointsman.fallback.allow-tier-up"],
  },
];

/**
 * Keys the server explicitly labels as cold-boot seed patterns. They look exactly like live routing
 * config and are not: they seed an empty registry at first boot and are ignored forever after. The
 * page separates them for that reason - the old page listed them beside live values, which is how a
 * setting that does nothing gets read as a setting that does.
 */
export const SEED_ONLY_KEYS = new Set([
  "pointsman.routing.default-provider",
  "pointsman.routing.rules",
]);
