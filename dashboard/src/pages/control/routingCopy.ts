/**
 * The Routing page's words.
 *
 * <p><b>Who this is written for.</b> Someone who has never heard the word "routing" and does not
 * know what a deployment, a candidate or an arm is. The first version of this page assumed all
 * three and read as a glossary for people who already had the glossary. The rule here: a sentence
 * may introduce a term, but it must then be the sentence that explains it, and nothing may lean on
 * a word the reader has not been given yet.
 *
 * <p>Every description still traces to code - the strategy classes, {@code FallbackLadder}'s rung
 * list, the entries {@code ControlEffectiveService.routingBlock} serves. Plainer wording is not
 * licence to describe a mechanism that does not exist.
 */

/** The one-paragraph answer to "what is this page". Named after the project for a reason. */
export const WHAT_IS_ROUTING = {
  lead: "Routing is how Pointsman decides which AI model actually answers each request.",
  body: "A pointsman is the railway worker who throws the switches that send a train down one track "
    + "instead of another. The train does not choose; the pointsman does, by rules agreed in advance. "
    + "This page is those rules. When a request arrives asking for an answer, something has to decide "
    + "which model gets it - and if that model is broken or busy, which one gets it instead.",
  why: "You would care about this if you want cheaper answers for simple questions, a backup when a "
    + "provider goes down, or a slow rollout of a new model to a slice of your traffic. All three are "
    + "the same decision, made here.",
};

/** One routing strategy, in the words an operator needs rather than the algorithm's name. */
export interface StrategyDoc {
  name: string;
  /** What it does, said to someone who does not know the algorithm. */
  summary: string;
  /** The situation it is the right answer to. */
  useWhen: string;
  kind: "fixed" | "chance" | "measured" | "learning";
}

export const STRATEGY_KIND_COPY: Record<StrategyDoc["kind"], string> = {
  fixed: "Always makes the same choice. Predictable, and tells you nothing about the options you never tried.",
  chance: "Rolls a dice. The spread is what later lets you compare the options fairly.",
  measured: "Checks a number right now and picks on it. Reacts quickly; remembers nothing.",
  learning: "Remembers how past answers turned out and picks accordingly.",
};

/**
 * The ten strategies the registry can resolve. An unknown or absent name falls back to the
 * configured default rather than failing, which is why the page shows the default prominently.
 */
export const STRATEGIES: StrategyDoc[] = [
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
];

/** One rung of the fallback ladder, in the order it is walked. */
export interface RungDoc { label: string; detail: string }

export const FALLBACK_RUNGS: RungDoc[] = [
  { label: "Ask the same one again",
    detail: "Some failures are a blip. One quick retry catches those before anything more drastic happens." },
  { label: "The same model, from somewhere else",
    detail: "If you have the same model set up through more than one route, try the others. Trying to get exactly what was asked for comes before offering a substitute." },
  { label: "The backup you named yourself",
    detail: "If you wrote down a fallback for this model, that is next. What you asked for beats anything Pointsman would work out on its own." },
  { label: "A close relative",
    detail: "Another model from the same family - the nearest thing to what was asked for." },
  { label: "Something in the same bracket",
    detail: "A different family, but around the same capability and price." },
  { label: "Something better",
    detail: "Trading up costs more, so this is off unless you switch it on." },
  { label: "Something cheaper",
    detail: "Last resort, and a real drop in quality. Better than no answer, worse than the right one." },
];

/** The four stages a request passes through, said in the order they happen. */
export interface StageDoc {
  n: number;
  /** A verb phrase, not a noun phrase: this page is about things happening. */
  title: string;
  /** The question this stage answers, in the reader's words. */
  question: string;
  /** What actually happens, assuming nothing. */
  body: string;
  /** Config keys governing this stage, matched by exact key. */
  keys: string[];
}

export const STAGES: StageDoc[] = [
  {
    n: 1,
    title: "Work out which model was asked for",
    question: "What did the caller actually ask for?",
    body: "A request arrives naming a model, like \"gpt-4o\". Pointsman looks that name up. You can "
      + "also register nicknames, so your teams can ask for \"fast-model\" and change what that "
      + "points at later without anyone editing their code. Two things can go differently here: the "
      + "name might be one Pointsman has never heard of, or the request might not name a model at all.",
    keys: ["pointsman.resolution.unknown-model", "pointsman.routing.smart-routing-enabled"],
  },
  {
    n: 2,
    title: "Gather the models that could answer it",
    question: "Who is available to take this?",
    body: "Often more than one model could do the job. A GROUP is a shortlist you write down in "
      + "advance - \"for everyday chat, any of these three will do\" - along with when it applies. "
      + "Groups are checked in order and the first one that fits takes the request. If none fits, "
      + "the request simply goes to the model it named. Anything currently broken, or resting after "
      + "recent failures, is dropped from the shortlist here.",
    keys: ["pointsman.routing.provider-limits", "pointsman.routing.cooldown-seconds"],
  },
  {
    n: 3,
    title: "Pick one of them",
    question: "Out of the shortlist, who serves this request?",
    body: "This only matters when a group put more than one model on the shortlist. A STRATEGY is "
      + "the rule for choosing between them. Some rules are fixed, some roll a dice, some check a "
      + "live number, and some learn from how past answers turned out. Each group can name its own "
      + "rule; the default below is used by any group that does not.",
    keys: ["pointsman.routing.default-strategy", "pointsman.bandit.exploration.floor",
      "pointsman.bandit.policy-service-url"],
  },
  {
    n: 4,
    title: "Try someone else if that fails",
    question: "The model we picked did not answer. Now what?",
    body: "Rather than handing back an error, Pointsman works down a list of substitutes - nearest "
      + "thing first, biggest compromise last - and stops as soon as one answers. It re-checks who "
      + "is actually healthy at every step, so it never retries into something that has just gone "
      + "down. There is a hard cap on attempts so a request cannot wander forever.",
    keys: ["pointsman.fallback.max-attempts", "pointsman.fallback.allow-tier-up"],
  },
];

/**
 * Keys the server labels as cold-boot seed patterns. They read exactly like live routing rules and
 * are ignored on every request, so the page separates them rather than listing them alongside.
 */
export const SEED_ONLY_KEYS = new Set([
  "pointsman.routing.default-provider",
  "pointsman.routing.rules",
]);

/** The jargon this page cannot avoid, each defined once, in the reader's words. */
export const GLOSSARY: { term: string; means: string }[] = [
  { term: "Model",
    means: "One AI you can send a question to, like gpt-4o or claude-sonnet-4-6. Different models cost different amounts and are good at different things." },
  { term: "Provider",
    means: "The company whose model it is, and the account you reach it through - OpenAI, Anthropic, or something you run yourself." },
  { term: "Group",
    means: "A shortlist of models you have decided are interchangeable for some kind of work, plus a note of when to use it." },
  { term: "Strategy",
    means: "The rule for choosing one model out of a shortlist. Ten are available and they are listed on this page." },
  { term: "Weight",
    means: "How big a share of traffic one model in a group should get. Only some strategies pay attention to it." },
  { term: "Fallback",
    means: "What happens after a model fails to answer: Pointsman tries substitutes in a fixed order rather than giving up." },
  { term: "Condition",
    means: "A test that decides whether a group applies to a request - usually checking a header the caller sent." },
];
