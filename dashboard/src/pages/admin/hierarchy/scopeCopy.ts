/**
 * The scope tree's words, and the translations from the server's enums into them.
 *
 * <p><b>Why this file exists.</b> The page was rendering the wire vocabulary raw - REQUESTS,
 * BLOCK, ROLLING 1 MINUTE, SCOPE, "binds at", "composed by intersection" - to a reader who has
 * never met the scope model. Every one of those is a precise term with a precise meaning, and none
 * of them explains itself. Kept beside the page so a label and its explanation cannot drift apart.
 *
 * <p>Every mapping below is transcribed from the Java enums rather than guessed:
 * {@code LimitAmount}, {@code LimitAction}, {@code LimitAttribute}, {@code LimitWindow} and
 * {@code Role}. Where the server can send a value this file does not know, the raw value is shown
 * rather than a wrong friendly name.
 */

/** What a limit counts - {@code LimitAmount}. */
export const AMOUNT_LABEL: Record<string, string> = {
  REQUESTS: "Requests",
  TOKENS: "Tokens",
  INPUT_TOKENS: "Input tokens",
  OUTPUT_TOKENS: "Output tokens",
  COST: "Spend",
};

/** {@code COST} is money; everything else is a count. Drives the $ prefix and nothing else. */
export const isMoney = (amount: string) => amount === "COST";

/**
 * What happens when a limit is reached - {@code LimitAction}. The whole ladder is honoured
 * server-side, and the difference between "counted" and "refused" is the thing an operator most
 * needs to know before trusting a number on this page.
 */
export const ACTION_COPY: Record<string, { label: string; means: string; severe: boolean }> = {
  WARN:         { label: "warns", means: "counted and reported, but nothing is refused", severe: false },
  THROTTLE:     { label: "slows down", means: "the request waits for room rather than failing", severe: false },
  DEGRADE:      { label: "falls back", means: "served by the cheaper model the rule names instead", severe: false },
  BLOCK:        { label: "refuses", means: "the request is turned away once this is reached", severe: true },
  HALT_SESSION: { label: "halts the session", means: "refuses, and keeps refusing for the rule's duration", severe: true },
};

/** {@code LimitAttribute} - what the budget is counted against. */
export const SUBJECT_COPY: Record<string, string> = {
  SCOPE: "everything under this level, added together",
  MODEL: "each model separately",
};

/**
 * The window, serialised by the controller as `KIND count UNIT` (for example
 * `ROLLING 1 MINUTE`). Rolling is a trailing period that never resets; calendar resets on the
 * boundary - a distinction that changes when a budget frees up, so it is said rather than shown.
 */
export function windowCopy(window: string | null): { text: string; hint: string | null } {
  if (!window) return { text: "no window - counted forever", hint: null };
  const [kind, count, unit] = window.split(/\s+/);
  const n = Number(count);
  const period = Number.isFinite(n) && unit
    ? `${n === 1 ? "" : `${n} `}${unit.toLowerCase()}${n === 1 ? "" : "s"}`
    : window.toLowerCase();
  if (kind === "ROLLING") {
    return { text: `per ${period}`, hint: "a trailing window - it never resets, it just forgets the oldest" };
  }
  if (kind === "CALENDAR") {
    return { text: `per ${period}`, hint: "a calendar window - the whole budget frees up at the boundary" };
  }
  return { text: window.toLowerCase(), hint: null };
}

/** {@code Role}, weakest first - the ordering IS the delegation rule, so it is explicit here too. */
export const ROLE_COPY: { role: string; can: string }[] = [
  { role: "VIEWER", can: "can look at this level and everything under it" },
  { role: "DEVELOPER", can: "can use it - send requests against its keys" },
  { role: "ADMIN", can: "can configure it: limits, allowed models, keys" },
  { role: "OWNER", can: "can create levels under it and hand out access" },
];

export const KIND_COPY: Record<string, { label: string; means: string }> = {
  PLATFORM: { label: "Platform", means: "the top of the tree. There is exactly one, and it is never created here." },
  TENANT: { label: "Tenant", means: "one customer or business unit. Nothing crosses between tenants." },
  GROUP: { label: "Group", means: "any division inside a tenant - a team, a product, an environment." },
};

/** The primer: what this page is, before any of its vocabulary is used. */
export const WHAT_IS_A_SCOPE = {
  lead: "A scope is one level of your organisation, and the tree is how those levels nest.",
  body: "The platform sits at the top. Under it is one tenant per customer or business unit, and "
    + "under a tenant you can nest as many groups as you need - a team, a product, an environment. "
    + "Every level can carry spending limits and a list of models it is allowed to use, and it can "
    + "give people access.",
  inherit: "Everything flows downwards. A limit set on a tenant applies to every group inside it, "
    + "and access granted at one level reaches everything below it. A level can only ever make "
    + "things TIGHTER than what it inherits - never looser - so you can hand a team its own "
    + "corner of the tree without being able to lose track of what it can reach.",
};

export const TERMS: { term: string; means: string }[] = [
  { term: "Scope",
    means: "One level in the tree. The platform at the top, a tenant per customer, groups below that." },
  { term: "Grant",
    means: "One person given one role at one level. It reaches everything below that level too." },
  { term: "Role",
    means: "What that person may do. Viewer, developer, admin and owner, in increasing strength." },
  { term: "Binds",
    means: "Which level's limit is the one actually stopping you. When several levels set the same "
      + "kind of limit, the smallest number anywhere on the path wins - so the binding level is "
      + "usually not the one nearest you." },
  { term: "Path",
    means: "The chain of levels from the top of the tree down to the one you have selected. Limits "
      + "and allowed models are worked out across the whole chain, not just the level itself." },
];
