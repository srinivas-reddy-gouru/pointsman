import type { ConfigEntry, GroupValue } from "@/lib/control";
import {
  EXTERNAL_STRATEGIES, GUARDED_STRATEGIES, LEARNING_STRATEGIES, MEASURED_STRATEGIES, availabilityFrom, canonicalStrategy,
  strategyStatus, taskHint, taskModelsFrom,
} from "@/pages/control/strategyCatalog";

/**
 * The routing walkthrough's engine: given the live configuration and a made-up request, work out
 * what the rules on this page say would happen to it, and explain each step in words.
 *
 * <p><b>This traces configuration. It sends nothing.</b> No request is made, no provider is called,
 * and the answer is what the CONFIG implies, not what a live gateway did. That distinction is
 * stated on the page too, because a walkthrough that reads like a live trace is a lie a newcomer
 * has no way to catch.
 *
 * <p><b>How groups actually work</b>, corrected after review. A group is resolved BY THE NAME THAT
 * WAS ASKED FOR - {@code CandidateResolver} is literally {@code groups().get(requestedModel)}. It is
 * a name you request, like a stand-in model, NOT a rule that intercepts requests aimed elsewhere.
 * Asking for a plain model consults no group at all. An earlier version of this file had it the
 * other way round and told a reader who asked for one model that a group might serve them another,
 * which was a false statement about their gateway.
 *
 * <p>A group's {@code when:} condition is a further gate on top of that name match: ask for the
 * group, and if the condition does not hold the request falls through to the plain routing rules
 * rather than using the group.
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
  /**
   * Whether the pretend request's tenant has opted in to external classification. The page has no
   * trusted tenant identity and the admin read projects only an allowlist COUNT, so this is unknown
   * unless the reader says otherwise - and while it is unknown the walkthrough may not name a
   * winner: the real strategy checks the allowlist BEFORE the hint, and a tenant outside it gets
   * the first eligible model whatever the hint said.
   */
  tenantEligibility?: "allowed" | "denied" | "unknown";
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

/**
 * Which way the request went at each fork - what the diagram highlights.
 *
 * <p>Kept separate from the prose steps on purpose: a diagram that infers its own path by
 * string-matching the explanations would drift from them the first time a sentence is reworded.
 */
export interface SimPath {
  /** The name asked for is a configured group, not a single model. */
  askedForGroup: boolean;
  /** Did the group's condition hold? null = the group has no condition, or it cannot be checked. */
  conditionFits: boolean | null;
  /** The request got a shortlist with more than one option, so a rule had to choose. */
  choiceMade: boolean;
  /** Rejected before any provider was called. */
  rejected: boolean;
  /** The last stage that ran. */
  reached: number;
}

export interface SimResult {
  steps: SimStep[];
  /** True when the walkthrough could name a single served candidate. */
  settled: boolean;
  path: SimPath;
  /**
   * The structured resolution, for surfaces that COMPARE two walkthroughs (the rehearse tab's
   * probe diff). Same reasoning as {@link SimPath}: a diff that string-matched the prose steps
   * would drift the first time a sentence was reworded, so the facts ride separately.
   */
  resolution: SimResolution;
}

export interface SimResolution {
  /** The models that could serve: a group's candidates, or the one model asked for by name.
   *  Empty when the request is rejected before any shortlist forms. Provider is null for a
   *  plain-model request - routing config does not say who deploys it; the registry does. */
  shortlist: { provider: string | null; model: string }[];
  /** The rule that picks, when a choice exists between more than one candidate. */
  strategy: string | null;
  /** ONLY when the pick is knowable from config alone: a priority strategy's first candidate, or
   *  a shortlist of one. Weighted, random, measured and learning picks are null - the honest
   *  answer, not a missing feature. */
  deterministicPick: string | null;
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

// The strategy kinds come from the ONE catalog (strategyCatalog.ts); this file used to keep its
// own "measured" and "learning" sets, which is how a wired strategy came to be called "not a rule".
const MEASURED = MEASURED_STRATEGIES;
const LEARNING = LEARNING_STRATEGIES;
const EXTERNAL = EXTERNAL_STRATEGIES;
const GUARDED = GUARDED_STRATEGIES;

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
  const path: SimPath = {
    askedForGroup: false, conditionFits: null, choiceMade: false, rejected: false, reached: 0,
  };
  const resolution: SimResolution = { shortlist: [], strategy: null, deterministicPick: null };
  const done = (settled: boolean): SimResult => {
    path.reached = Math.max(...steps.map((s) => s.stage), 0);
    return { steps, settled, path, resolution };
  };

  const defaultStrategy = String(byKey.get("pointsman.routing.default-strategy")?.value ?? "weighted-random");
  const smart = byKey.get("pointsman.routing.smart-routing-enabled")?.value === true;
  const unknownRule = String(byKey.get("pointsman.resolution.unknown-model")?.value ?? "reject");
  const maxAttempts = Number(byKey.get("pointsman.fallback.max-attempts")?.value ?? 3);
  const tierUp = byKey.get("pointsman.fallback.allow-tier-up")?.value === true;
  // What the gateway said is WIRED right now (absent on an older gateway), and the operator's
  // task ranking when Jev is on. Both are read, never inferred.
  const availability = availabilityFrom(entries);
  const rankings = taskModelsFrom(entries);

  // The only model names this page can see are the ones groups mention. That is NOT the registry -
  // the registry lives under Connect and is not fetched here. So when there is nothing to check
  // against, the walkthrough must not claim a name is unknown: it would report "reject" for a model
  // that routes perfectly well. It says it cannot verify instead.
  const known = new Set(groups.flatMap((g) => g.value.candidates.map((c) => c.model)));
  const canCheckNames = known.size > 0;
  const groupNames = new Set(groups.map((g) => g.name));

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
      path.rejected = true;
      return done(false);
    }
  } else if (groupNames.has(req.model)) {
    path.askedForGroup = true;
    steps.push({
      stage: 1, status: "ok",
      title: "Work out which model was asked for",
      outcome: `"${req.model}" is a GROUP, not a single model.`,
      because: "A group is a shortlist you set up and gave a name to. Asking for it means \"any of "
        + "these will do\" - so unlike naming a model directly, there is a choice to be made further "
        + "down.",
    });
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
    if (rejects) { path.rejected = true; return done(false); }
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
      outcome: `"${req.model}" is a single model, asked for by name.`,
      because: "A name is matched against the registry directly, or through any nickname you gave "
        + "it. Because this is a model and not a group, nothing else can be substituted for it "
        + "unless it actually fails.",
    });
  }

  // ── stage 2: is that name a group, or a single model? ───────────────────────
  //
  // CORRECTED after review. This previously treated groups as rules that intercept ANY request
  // whose condition fits, and told a reader who asked for claude-haiku-4-5 that a group would take
  // it and might serve gpt-4o-mini instead. That is not what the gateway does.
  // CandidateResolver.resolveInternal is `properties.groups().get(requestedModel)`: a group is
  // looked up BY THE NAME THAT WAS ASKED FOR. It is a name you request, like a stand-in model - not
  // an interceptor. Ask for a plain model and no group is consulted at all.
  const asked = groups.find((g) => g.name === req.model) ?? null;
  let chosen: ParsedGroup | null = null;

  if (asked) {
    const verdict = evaluate(asked.value.when, req.headers);
    const names = asked.value.candidates.map((c) => `${c.provider} / ${c.model}`).join(", ");
    path.conditionFits = verdict.matched;
    if (verdict.matched === true) {
      chosen = asked;
      resolution.shortlist = asked.value.candidates.map((c) => ({ provider: c.provider, model: c.model }));
      steps.push({
        stage: 2, status: "ok",
        title: "Gather the models that could answer it",
        outcome: `The shortlist is ${asked.value.candidates.length} model${asked.value.candidates.length === 1 ? "" : "s"}: ${names}.`,
        because: `"${asked.name}" is a group, so asking for it means "any of these will do" - and ${verdict.why}. Anything currently broken, or resting after recent failures, is dropped from the shortlist here.`,
      });
    } else if (verdict.matched === false) {
      steps.push({
        stage: 2, status: "warn",
        title: "Gather the models that could answer it",
        outcome: `The group's condition does not fit, so the shortlist falls back to the plain routing rules.`,
        because: `"${asked.name}" only applies when its condition holds, and ${verdict.why}. When it does not, the request does not use the group at all.`,
      });
    } else {
      steps.push({
        stage: 2, status: "unknown",
        title: "Gather the models that could answer it",
        outcome: `If the group's condition fits, the shortlist is: ${names}.`,
        because: `"${asked.name}" is a group, but ${verdict.why}. If it does not fit, the request falls back to the plain routing rules instead.`,
      });
    }
  } else {
    if (req.model.trim() !== "") resolution.shortlist = [{ provider: null, model: req.model }];
    steps.push({
      stage: 2, status: "ok",
      title: "Gather the models that could answer it",
      outcome: `Just the one: "${req.model}" itself.`,
      because: "You asked for a specific model by name, so that is what gets used. Groups are not "
        + "consulted here - a group is a NAME YOU ASK FOR, not a rule that intercepts other requests. "
        + "Nothing can quietly substitute a different model at this stage.",
      detail: groups.length > 0
        ? groups.map((g) => ({
            label: g.name,
            note: `ask for "${g.name}" instead and you get a choice of ${g.value.candidates.length}: `
              + g.value.candidates.map((c) => c.model).join(", ")
              + (g.value.when ? " (when its condition fits)" : ""),
          }))
        : undefined,
    });
  }

  // ── stage 3: who serves it? ──────────────────────────────────────────────────
  // Canonical (bean) name: a group configured with a yaml alias such as `cost` runs cost-based,
  // and every branch below is keyed on bean names. The alias is legal config, not a typo.
  const strategy = canonicalStrategy(chosen?.value.strategy ?? defaultStrategy);
  const candidates = chosen?.value.candidates ?? [];
  path.choiceMade = !!chosen && candidates.length > 1;
  if (path.choiceMade) resolution.strategy = strategy;
  if (chosen && candidates.length === 1) {
    resolution.deterministicPick = `${candidates[0].provider} / ${candidates[0].model}`;
  } else if (!chosen && req.model.trim() !== "" && resolution.shortlist.length === 1) {
    resolution.deterministicPick = req.model;
  } else if (path.choiceMade && strategy === "priority") {
    resolution.deterministicPick = `${candidates[0].provider} / ${candidates[0].model}`;
  }

  if (!chosen || candidates.length <= 1) {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "Nothing to pick - there is only one option.",
      because: chosen
        ? "This group has a single model on its shortlist, so there is no choice to make."
        : "Choosing only happens when you asked for a group and it put more than one model on the shortlist.",
    });
  } else if (GUARDED.has(strategy) && strategyStatus(strategy, availability) === "unregistered") {
    // A guarded rule never degrades: RoutingStrategyRegistry refuses to start a gateway whose group names it while its
    // feature switch is off, so there is no "default rule decides" morning to describe.
    steps.push({
      stage: 3, status: "stop",
      title: "Pick one of them",
      outcome: `The group asks for "${strategy}", which is switched off, so the gateway refuses to start with this configuration.`,
      because: `"${strategy}" must never quietly become another rule: serving an unevaluated model under a quality promise would be worse than not serving. Switch it on (pointsman.quality.enabled) or name a different rule for this group.`,
    });
    path.rejected = true;
    return done(false);
  } else if (GUARDED.has(strategy)) {
    steps.push({
      stage: 3, status: "unknown",
      title: "Pick one of them",
      outcome: "The cheapest model on the shortlist that the active quality policy qualifies for this task - or the baseline model the policy names when none is qualified.",
      because: `The "${strategy}" rule reads a published quality policy this page does not have. Only models with unexpired evaluation evidence for the task's profile can be chosen; fallbacks, stickiness and the response cache stay inside that set. With no policy loaded, every request to this group is refused (503 quality_policy_unavailable) rather than guessed.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "eligible only if qualified, or if it is the baseline" })),
    });
  } else if (strategyStatus(strategy, availability) === "unregistered") {
    // Known to the vocabulary, no bean behind it: a feature switch is off. That is a different
    // morning from a typo, and the sentence must say which. The default rule is what decides.
    resolution.strategy = defaultStrategy;
    steps.push({
      stage: 3, status: "warn",
      title: "Pick one of them",
      outcome: `The group asks for "${strategy}", a rule Pointsman knows but has switched off, so the default rule "${defaultStrategy}" decides instead.`,
      because: `"${strategy}" needs its feature switched on in the gateway's configuration - a restart, not a refresh. Until then the group degrades to the default rule rather than failing, so requests are still answered, just not by the rule written here.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "in the running under the default rule" })),
    });
  } else if (strategy === "weighted-random") {
    const total = candidates.reduce((s, c) => s + (c.weight ?? 1), 0);
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "One is drawn at random, but not evenly - the weights decide how often each one wins.",
      because: `The "${chosen.name}" group uses weighted-random${chosen.value.strategy ? "" : " (the default, because this group names no rule of its own)"}. Send the same request a thousand times and the split settles near these shares.`,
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
      because: "The priority rule never varies. The others are only ever reached if this one fails.",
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
      because: "Round-robin shares work out by counting, not by chance - so which one YOUR request gets depends on how many came just before it.",
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "takes its turn in rotation" })),
    });
  } else if (strategy === "random") {
    steps.push({
      stage: 3, status: "ok",
      title: "Pick one of them",
      outcome: "One is picked completely at random, with no preference.",
      because: "The random rule treats every model on the shortlist as equally good.",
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
      because: `The "${strategy}" rule reads a live measurement that only exists inside the running gateway, so this page can tell you the rule but not the winner.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "in the running" })),
    });
  } else if (LEARNING.has(strategy)) {
    steps.push({
      stage: 3, status: "unknown",
      title: "Pick one of them",
      outcome: "Whichever the router currently believes scores best - and sometimes deliberately not.",
      because: `The "${strategy}" rule learns from how past answers turned out. It usually picks its current favourite, and now and then tries another on purpose so it never stops noticing a model that has quietly got better or worse. What it believes right now is on Observe > Belief state.`,
      detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "an option the router is learning about" })),
    });
  } else if (EXTERNAL.has(strategy)) {
    // The classifier is OUTSIDE this page and outside this gateway. The walkthrough never calls
    // it and never guesses its label. The one thing it CAN settle offline is a valid X-Task-Type
    // hint, because a hint stands in for the call: the ranking then applies, inside the shortlist.
    const hint = taskHint(req.headers);
    const ranking = hint !== null && rankings !== null ? rankings[hint] : undefined;
    const eligibility = req.tenantEligibility ?? "unknown";
    const first = candidates[0];
    if (eligibility === "denied") {
      // The allowlist is checked BEFORE the hint and BEFORE any call: a tenant outside it gets
      // the first eligible model, nothing is classified and nothing is exported - hint or no hint.
      resolution.deterministicPick = `${first.provider} / ${first.model}`;
      steps.push({
        stage: 3, status: "ok",
        title: "Pick one of them",
        outcome: hint !== null
          ? `This tenant has not opted in to Jev, so the hint is not applied and the first model takes it: ${first.provider} / ${first.model}.`
          : `This tenant has not opted in to Jev, so nothing is classified or exported and the first model takes it: ${first.provider} / ${first.model}.`,
        because: `The "${strategy}" rule checks the tenant's opt-in before it reads any hint or calls anything. Outside the allowlist the group behaves like priority, and no conversation leaves the gateway.`,
        detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, picked: c === first, note: c === first ? "first on the list" : "not reached" })),
      });
    } else if (hint !== null && ranking !== undefined) {
      const ranked = ranking.map((m) => candidates.find((c) => c.model === m)).find((c) => c !== undefined);
      const pick = ranked ?? first;
      if (eligibility === "allowed") {
        // Both facts known (opted in, valid hint): the pick is deterministic and no call is made.
        resolution.deterministicPick = `${pick.provider} / ${pick.model}`;
        steps.push({
          stage: 3, status: "ok",
          title: "Pick one of them",
          outcome: ranked
            ? `The X-Task-Type hint "${hint}" applies your ranking: ${pick.provider} / ${pick.model}.`
            : `The X-Task-Type hint "${hint}" names nothing on this shortlist, so the first model takes it: ${pick.provider} / ${pick.model}.`,
          because: `A valid hint stands in for the outside classifier, so no call is made. The first model in your "${hint}" ranking that is also on the shortlist takes it; a hint cannot add a model the shortlist does not already allow.`,
          detail: candidates.map((c) => ({
            label: `${c.provider} / ${c.model}`,
            picked: c === pick,
            note: c === pick ? (ranked ? "first ranked model on the shortlist" : "first on the list")
              : ranking.includes(c.model) ? "ranked lower for this task" : "not in this task's ranking",
          })),
        });
      } else {
        // Eligibility unknown: a CONDITIONAL preview, never a winner. The real strategy reads the
        // allowlist first, and this page cannot see who the tenant is.
        steps.push({
          stage: 3, status: "unknown",
          title: "Pick one of them",
          outcome: ranked && ranked !== first
            ? `If this tenant has opted in to Jev, your "${hint}" ranking picks ${ranked.provider} / ${ranked.model}; if not, the first model takes it: ${first.provider} / ${first.model}.`
            : `Either way the first model takes it: ${first.provider} / ${first.model}${ranked ? " - it is also the top of your \"" + hint + "\" ranking on this shortlist" : " - your \"" + hint + "\" ranking names nothing on this shortlist"}.`,
          because: `A valid hint stands in for the outside classifier, so no call is made - but the "${strategy}" rule checks the tenant's opt-in before it reads the hint, and this page does not know who the tenant is (the settings show only how many tenants opted in). Say whether the tenant opted in to settle it.`,
          detail: candidates.map((c) => ({
            label: `${c.provider} / ${c.model}`,
            note: c === ranked && c !== first ? "if the tenant opted in" : c === first ? (ranked === first ? "either way" : "if the tenant has not opted in") : ranking.includes(c.model) ? "ranked lower for this task" : "not in this task's ranking",
          })),
        });
      }
    } else {
      steps.push({
        stage: 3, status: "unknown",
        title: "Pick one of them",
        outcome: "Whichever model the outside classifier's task label maps to in your ranking - or the first on the list if it declines to say.",
        because: `The "${strategy}" rule sends the conversation to a separate classifier and applies the ranking you wrote for the kind of work it names. This page makes no such call and does not guess the label. A request carrying a valid X-Task-Type hint skips the call; one that declares tools, exceeds the input limits, or that the classifier cannot place with confidence, gets the first model on the shortlist.`,
        detail: candidates.map((c) => ({ label: `${c.provider} / ${c.model}`, note: "in the running" })),
      });
    }
  } else {
    steps.push({
      stage: 3, status: "warn",
      title: "Pick one of them",
      outcome: `The group asks for "${strategy}", which is not a rule Pointsman has.`,
      because: "An unrecognised name falls back to the default rule rather than failing, so requests are still answered - but not by the rule written down here.",
    });
  }

  // ── stage 4: what if it fails? ───────────────────────────────────────────────
  steps.push({
    stage: 4, status: "ok",
    title: "Try someone else if that fails",
    outcome: `Pointsman tries up to ${maxAttempts} time${maxAttempts === 1 ? "" : "s"} in total before giving up.`,
    because: `It works down a fixed list of substitutes: the same model somewhere else first, then any chain you declared yourself, then close relatives, then the same price bracket.${tierUp ? " It is allowed to reach for a pricier model if it must." : " It will not reach for a pricier model - that is switched off."} It re-checks who is healthy at every step, so it never retries into something that has just gone down.`,
  });

  return done(true);
}
