import type { DryRunResponse, EffectiveConfig } from "@/lib/control";
import type { Provider, Model } from "@/lib/registry";
import type { BeliefState } from "@/lib/bandit";
import type { SimResult } from "@/pages/control/routeSim";

/**
 * The Control Canvas's stage model and probe verdicts - Phase 1 of the configuration revamp.
 *
 * <h2>What this is</h2>
 *
 * <p>The canvas draws the one journey every request takes - identity, allow set, capability,
 * limits, guardrails, cache, route, provider, learn - and lets the operator drop a made-up request
 * through it. Each stage answers with what CURRENT CONFIGURATION says it would do. This module is
 * the pure half: given the query results and the probe, produce the verdicts. The page renders
 * them; nothing here fetches.
 *
 * <h2>The honesty contract, inherited from routeSim verbatim</h2>
 *
 * <p>A verdict is only ever one of two kinds of claim. Either the stage's answer is DERIVABLE -
 * from the config wire, from the registry, or from a real server answer like the guardrail dry
 * run - and then it is stated with its grounds; or it is not, and the verdict says "cannot be
 * checked here" with the reason, never a guess. The stages that cannot be checked are not
 * failures of this page - they are facts about where the truth lives (a key's identity and its
 * allow set are resolved per request, server-side), and saying so teaches more than a fabricated
 * green tick would.
 *
 * <p>Two wire vocabularies this module leans on, both server-guaranteed:
 * <ul>
 *   <li>The guardrail dry run's verdicts are a CLOSED SET - "would pass", "would block", "would
 *       flag", "would redact[: n]", "would fail closed", "would fail open", plus the non-verdicts
 *       "not reached" / "external — not evaluated" / "no response provided".
 *       {@code GuardrailDryRunService}'s javadoc pins the vocabulary, so branching on it is
 *       reading the wire, not string-scraping prose.</li>
 *   <li>Routing verdicts come from {@code routeSim.simulate}, which already refuses to evaluate
 *       SpEL it cannot check and refuses to invent winners for measured strategies.</li>
 * </ul>
 */

export type StageId =
  | "identity" | "allow" | "capability" | "limits" | "guardrails"
  | "cache" | "route" | "provider" | "learn";

export type VerdictStatus = "ok" | "warn" | "stop" | "unknown";

export interface StageVerdict {
  status: VerdictStatus;
  /** The chip on the stage node - a few words. */
  text: string;
  /** The expanded sentence in the drawer - why, in the reader's words. */
  because: string;
}

export interface StageMeta {
  id: StageId;
  name: string;
  /** What happens at this stage, for someone who has never read the pipeline. One sentence. */
  story: string;
  /** Where the full module lives. Null: no config page owns this stage (it is engine behavior). */
  configPath: string | null;
  configLabel: string | null;
}

/** The order is the pipeline's real order - the same stages reconstructFlow rebuilds. */
export const STAGES: StageMeta[] = [
  {
    id: "identity", name: "Identity",
    story: "The key on the request resolves to who is calling: its organization, app, and person. "
      + "Everything after this is scoped by that answer.",
    configPath: "/connect/keys", configLabel: "API keys",
  },
  {
    id: "allow", name: "Allow set",
    story: "The caller's key carries an effective set of models it may reach, computed from every "
      + "level above it. A model outside that set is refused before anything else happens.",
    configPath: "/connect/catalog", configLabel: "Model catalog",
  },
  {
    id: "capability", name: "Capability",
    story: "A request that needs tools or vision is only routed to models that declare they can. "
      + "Nothing declares anything by default - a fresh registry refuses tool calls until you say "
      + "which models support them.",
    configPath: "/connect/models", configLabel: "Models",
  },
  {
    id: "limits", name: "Limits & budget",
    story: "Four levels can each cap this request - organization, app, person, key - and the "
      + "tightest one wins, per metric. A request over any cap is refused with the level and "
      + "metric named in the response.",
    configPath: "/control/budgets", configLabel: "Budgets & limits",
  },
  {
    id: "guardrails", name: "Guardrails",
    story: "The request's text walks a chain of rules in order. A rule can pass it, block it, "
      + "redact it, or just flag it - and the same chain runs again over the response.",
    configPath: "/control/guardrails", configLabel: "Guardrails",
  },
  {
    id: "cache", name: "Cache",
    story: "An answer already given can be served again: first a byte-exact match, then a "
      + "semantic one above the similarity threshold. Tenant-scoped - one org's answers are "
      + "never served to another.",
    configPath: "/control/cache", configLabel: "Cache",
  },
  {
    id: "route", name: "Route",
    story: "The name you asked for resolves to the model that actually serves: a group picks "
      + "among candidates by its strategy, and a failed provider walks the fallback ladder.",
    configPath: "/control/routing", configLabel: "Routing",
  },
  {
    id: "provider", name: "Provider",
    story: "The chosen model's provider takes the call. Its health, credentials and timeout are "
      + "configuration; its latency is not.",
    configPath: "/connect/providers", configLabel: "Providers",
  },
  {
    id: "learn", name: "Learn",
    story: "After the response, the call is scored - latency, cost, quality signals - and the "
      + "router's belief about the model that served is updated. The next request is routed by "
      + "what this one taught.",
    configPath: "/observe/belief", configLabel: "Belief state",
  },
];

/** What the operator assembled in the probe bar. */
export interface Probe {
  model: string;
  taskType: string;
  message: string;
  wantsTools: boolean;
  headers: Record<string, string>;
}

export interface ProbeInputs {
  probe: Probe;
  /** null = not traced yet, or the query is still loading. */
  sim: SimResult | null;
  dryRun: DryRunResponse | null;
  dryRunFailed: boolean;
  config: EffectiveConfig | null;
  providers: Provider[] | null;
  models: Model[] | null;
  belief: BeliefState | null;
}

/**
 * Does a registry model declare a feature? Rows write features as
 * {@code capabilities: {"features": ["tools"]}} (the README's own example); the catalog's wire
 * uses uppercase tokens. Matched case-insensitively so this cannot break on the casing seam.
 */
export function declaresFeature(m: Model, feature: string): boolean {
  const features = (m.capabilities as { features?: unknown } | null)?.features;
  if (!Array.isArray(features)) return false;
  return features.some((f) => typeof f === "string" && f.toLowerCase() === feature.toLowerCase());
}

const UNKNOWN_IDENTITY: StageVerdict = {
  status: "unknown",
  text: "cannot be checked here",
  because: "A config trace carries no key, and identity is resolved per request by the server. "
    + "What CAN be said: this stage never guesses - a request with no usable key stops here.",
};

/** The full verdict set for one probe. Pure - a function of its inputs, so it is testable. */
export function assembleVerdicts(inputs: ProbeInputs): Record<StageId, StageVerdict> {
  const { probe, sim, dryRun, dryRunFailed, config, providers, models, belief } = inputs;

  return {
    identity: UNKNOWN_IDENTITY,

    allow: {
      status: "unknown",
      text: "cannot be checked here",
      because: "Each key's allowed set is computed server-side from every level above it. For a "
        + "specific key, the Model catalog answers exactly - paste the key there and the listing "
        + "is that key's own set, computed by the same code the request path uses.",
    },

    capability: capabilityVerdict(probe, models),

    limits: {
      status: "unknown",
      text: "depends on the caller",
      because: "Whether a cap closes depends on who is calling and what they have already spent - "
        + "not on configuration alone. Pick a key in this drawer to see the four levels, which "
        + "one binds each metric, and the exact refusal a caller would get.",
    },

    guardrails: guardrailVerdict(dryRun, dryRunFailed),

    cache: cacheVerdict(config),

    route: routeVerdict(sim),

    provider: providerVerdict(providers),

    learn: learnVerdict(belief),
  };
}

function capabilityVerdict(probe: Probe, models: Model[] | null): StageVerdict {
  if (!probe.wantsTools) {
    return {
      status: "ok", text: "nothing to exclude",
      because: "This probe asks for no tools or vision, so no model is excluded on capability. "
        + "A request that does ask is only routed to models whose records declare support.",
    };
  }
  if (!models) {
    return { status: "unknown", text: "registry not loaded", because: "The model registry could not be read, so the capability check cannot be shown." };
  }
  const capable = models.filter((m) => declaresFeature(m, "tools"));
  if (capable.length === 0) {
    return {
      status: "stop", text: "no model declares tools",
      because: "This probe asks for tools and no model in the registry declares them, so the "
        + "request is refused with no_capable_model_allowed. Nothing declares capabilities by "
        + "default - add features: [tools] to the models that support them.",
    };
  }
  return {
    status: "ok", text: `${capable.length} of ${models.length} models qualify`,
    because: `This probe asks for tools. ${capable.length} of ${models.length} registry models `
      + `declare them (${capable.slice(0, 4).map((m) => m.model_id).join(", ")}${capable.length > 4 ? ", ..." : ""}); `
      + "routing will only consider those.",
  };
}

function guardrailVerdict(dryRun: DryRunResponse | null, failed: boolean): StageVerdict {
  if (failed) {
    return {
      status: "unknown", text: "dry run unavailable",
      because: "The dry-run endpoint could not be reached, so no verdict is shown. This page never "
        + "simulates guardrails client-side - the server's chain is the only honest evaluator.",
    };
  }
  if (!dryRun) {
    return { status: "unknown", text: "not traced yet", because: "Trace the probe to run its message through the real chain, server-side, with no side effects." };
  }
  // The verdict vocabulary is the server's own closed set (GuardrailDryRunService).
  const blocked = dryRun.rows.find((r) => r.verdict.startsWith("would block"));
  const flagged = dryRun.rows.filter((r) => r.verdict.startsWith("would flag")).length;
  const redacted = dryRun.rows.filter((r) => r.verdict.startsWith("would redact")).length;
  const evaluated = dryRun.rows.filter((r) => r.verdict !== "not reached").length;
  if (blocked) {
    return {
      status: "stop", text: `${blocked.name} would block`,
      because: `The ${blocked.stage} stage rule "${blocked.name}" would block this message - the `
        + "server's own dry run says so, not a client-side guess. Rules after it are not reached.",
    };
  }
  const extras = [
    redacted > 0 ? `${redacted} would redact` : null,
    flagged > 0 ? `${flagged} would flag (monitor - nothing stops)` : null,
  ].filter(Boolean).join(", ");
  return {
    status: "ok", text: `${evaluated} rule${evaluated === 1 ? "" : "s"} pass${extras ? " *" : ""}`,
    because: `The server's dry run walked this message through the chain: nothing blocks.`
      + (extras ? ` ${extras}.` : ""),
  };
}

function cacheVerdict(config: EffectiveConfig | null): StageVerdict {
  const threshold = config?.cache.find((e) => e.key === "pointsman.cache.modalities.text.threshold");
  const t = typeof threshold?.value === "number" ? threshold.value : null;
  return {
    status: "unknown",
    text: t != null ? `would check at ${t}` : "would check both tiers",
    because: "Hit or miss depends on what is already stored, which configuration cannot know. "
      + `What config decides: the exact tier is checked first, then the semantic tier`
      + (t != null ? ` at cosine similarity ${t}` : "")
      + ". The playground's repeat-send strip demonstrates a real hit end to end.",
  };
}

function routeVerdict(sim: SimResult | null): StageVerdict {
  if (!sim) {
    return { status: "unknown", text: "not traced yet", because: "Trace the probe to walk it through the routing rules." };
  }
  /*
   * The chip quotes the DECISION, not the walkthrough's tail. Stages 1-3 are identify / gather /
   * pick; stage 4 is the always-present fallback narration ("tries up to 3 times..."), which is
   * true of every request and therefore says nothing about this one. Quoting the last step put
   * that narration on the chip - the drawer's step list is where it belongs.
   */
  const last = [...sim.steps].reverse().find((st) => st.stage <= 3) ?? sim.steps[sim.steps.length - 1];
  if (sim.path.rejected) {
    return { status: "stop", text: "would be refused", because: last ? `${last.outcome} ${last.because}` : "The rules reject this request before any provider is called." };
  }
  if (!sim.settled) {
    return {
      status: "warn", text: "cannot name a single winner",
      because: last ? `${last.outcome} ${last.because}` : "The strategy in force decides from live "
        + "measurements this trace does not have, so the walkthrough names the rule and refuses to invent a pick.",
    };
  }
  return { status: "ok", text: last?.outcome ?? "resolves", because: last ? `${last.outcome} ${last.because}` : "" };
}

function providerVerdict(providers: Provider[] | null): StageVerdict {
  if (!providers) {
    return { status: "unknown", text: "not loaded", because: "The provider list could not be read." };
  }
  const enabled = providers.filter((p) => p.enabled);
  if (enabled.length === 0) {
    return {
      status: "stop", text: "no provider enabled",
      because: "Every provider is disabled, so nothing can serve any request. Enable one under Connect > Providers.",
    };
  }
  const broken = enabled.filter((p) => !p.credential_resolves);
  if (broken.length > 0) {
    return {
      status: "warn", text: `${broken[0].name}: credential missing`,
      because: `${broken.map((p) => p.name).join(", ")} ${broken.length === 1 ? "is" : "are"} enabled but `
        + "the environment variable behind the credential does not resolve - calls routed there "
        + "will fail and walk the fallback ladder.",
    };
  }
  return {
    status: "ok", text: `${enabled.length} provider${enabled.length === 1 ? "" : "s"} ready`,
    because: `${enabled.length} enabled, credentials resolve. Which one takes this call is the `
      + "route stage's answer; what happens if it fails is the fallback ladder's.",
  };
}

function learnVerdict(belief: BeliefState | null): StageVerdict {
  if (!belief) {
    return { status: "unknown", text: "not loaded", because: "The learner's state could not be read." };
  }
  if (!belief.enabled) {
    return {
      status: "unknown", text: "bandit routing off",
      because: "No learner is running - traffic is routed by the static strategies, and this stage "
        + "records nothing. A configuration state, not a failure.",
    };
  }
  if (!belief.fetched) {
    return {
      status: "warn", text: "no posteriors yet",
      because: "The learner is on but no parameters have arrived - routing continues from uniform "
        + "priors until the first successful poll.",
    };
  }
  return {
    status: "ok", text: `learning live - v${belief.version}`,
    because: "This call's outcome will be scored and folded into the router's belief. Posteriors "
      + `are held locally (version ${belief.version}) and sampling is in-process - the learner `
      + "being down never breaks traffic.",
  };
}

// ── first run ────────────────────────────────────────────────────────────────────────

export interface FirstRunStep {
  label: string;
  /** null = this step's completion is not verifiable from here; it renders as a link, never a claim. */
  done: boolean | null;
  path: string;
}

/**
 * The pipeline-lights-up checklist. Visible while the three verifiable steps are not all done.
 *
 * <p>The last step - sending a real request - is deliberately {@code done: null}: nothing this
 * page loads can verify it, and a checkbox that cannot be verified is a lying control. It renders
 * as the next action, pointing at the playground, and never claims a state.
 */
export function firstRunSteps(
  providers: Provider[] | null,
  models: Model[] | null,
  keysTotal: number | null,
): FirstRunStep[] {
  // An unloaded list is null (unverifiable), not false: a fresh page must not flash "not done"
  // over facts it has not read yet.
  return [
    { label: "Connect a provider", done: providers == null ? null : providers.length > 0, path: "/connect/providers" },
    { label: "Declare a model", done: models == null ? null : models.length > 0, path: "/connect/models" },
    { label: "Issue a key", done: keysTotal == null ? null : keysTotal > 0, path: "/connect/keys" },
    { label: "Send the first request", done: null, path: "/connect/playground" },
  ];
}

export function firstRunVisible(steps: FirstRunStep[]): boolean {
  return steps.slice(0, 3).some((s) => s.done === false);
}
