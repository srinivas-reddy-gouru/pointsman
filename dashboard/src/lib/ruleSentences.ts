import type { LimitRule } from "@/lib/rules";

/**
 * The sentence grammar - the record read back the way a person would say it. The storage shape
 * is a sentence already (a subject, a thing counted, a quantity, a period, a consequence); the
 * grid is what happens when the row shape leaks upward. Pure functions, unit-pinned.
 *
 * Plain ASCII throughout - no em dashes, middots, curly quotes, arrows or glyphs.
 *
 * THE FOLD PREDICATE IS EXACT, so the renderer is deterministic and an unusual pairing written
 * through the API cannot half-collapse: same governs (applies_when), same counts (amount), same
 * per (count_by), same window, one is warn, the other enforces, and the warn number is lower.
 * Anything else renders as two ordinary sentences.
 */

const money = (n: number): string =>
  "$" + n.toLocaleString("en-US", { maximumFractionDigits: 6 });

const count = (n: number): string => n.toLocaleString("en-US");

export function quantity(r: Pick<LimitRule, "amount" | "budget">): string {
  switch (r.amount) {
    case "cost": return money(r.budget);
    case "requests": return count(r.budget) + " requests";
    case "tokens": return count(r.budget) + " tokens";
    case "input_tokens": return count(r.budget) + " input tokens";
    case "output_tokens": return count(r.budget) + " output tokens";
    default: return count(r.budget) + " " + r.amount;
  }
}

const verb = (amount: string): string => (amount === "cost" ? "may spend" : amount === "requests" ? "may send" : "may use");

/** "per minute" / "per day" / "per calendar month" / "per 2 hours (rolling)". Calendar DAY reads
 *  as plain "per day" (the reset at midnight is what people mean by it); calendar week, month
 *  and year keep the word because the reset day is part of what was configured. A rolling
 *  window in a unit above the minute says so, since "per day" alone would read as calendar. */
export function windowPhrase(w: LimitRule["window"]): string {
  const unit = w.unit.toLowerCase();
  const many = w.count !== 1;
  const span = many ? `${w.count} ${unit}s` : unit;
  if (w.kind === "calendar") {
    return unit === "day" && !many ? "per day" : `per calendar ${span}`;
  }
  if (unit === "minute" || unit === "second" || unit === "hour") {
    return `per ${span}`;
  }
  return `per ${span} (rolling)`;
}

export function durationPhrase(seconds: number): string {
  if (seconds % 3600 === 0 && seconds >= 3600) {
    const h = seconds / 3600;
    return h === 1 ? "1 hour" : `${h} hours`;
  }
  if (seconds % 60 === 0 && seconds >= 60) {
    const m = seconds / 60;
    return m === 1 ? "1 minute" : `${m} minutes`;
  }
  return seconds === 1 ? "1 second" : `${seconds} seconds`;
}

const shortId = (v: string): string => (v.length > 8 ? v.slice(0, 8) : v);

/** The sentence's subject - who or what the rule meters. */
function subject(r: LimitRule, scopeNoun: string): string {
  const model = r.applies_when["model"];
  if (r.applies_when["principal"]) return "User " + shortId(r.applies_when["principal"]);
  if (r.applies_when["credential"]) return "Key " + shortId(r.applies_when["credential"]);
  if (r.count_by.includes("session")) return "Each agent session";
  if (r.count_by.includes("principal")) return "Each person";
  if (r.count_by.includes("credential")) return "Each key";
  if (model) return "Traffic to " + model;
  return scopeNoun;
}

/** The consequence, after the quantity and period. Block is the implied default and says
 *  nothing; the softer and harder rungs each say what they do. */
function consequence(r: LimitRule): string {
  switch (r.action) {
    case "warn": return ", warning only";
    case "throttle": return ", then slows down";
    case "degrade": return r.degrade_to ? `, then falls back to ${r.degrade_to}` : ", then falls back";
    case "halt_session":
      return r.action_duration_seconds
        ? `, then stops for ${durationPhrase(r.action_duration_seconds)}`
        : ", then stops";
    default: return "";
  }
}

/** One rule as one sentence. {@code warnAt} folds a paired warn threshold into this sentence. */
export function ruleSentence(r: LimitRule, scopeNoun: string, warnAt?: number): string {
  const model = r.applies_when["model"];
  const subj = subject(r, scopeNoun);
  const modelClause = model && !subj.startsWith("Traffic to ") ? ` for traffic to ${model}` : "";
  const warnClause = warnAt != null ? `, warning at ${quantity({ amount: r.amount, budget: warnAt })}` : "";
  return `${subj} ${verb(r.amount)} ${quantity(r)} ${windowPhrase(r.window)}${modelClause}${warnClause}${consequence(r)}.`;
}

const sameRecord = (a: Record<string, string>, b: Record<string, string>): boolean => {
  const ak = Object.keys(a).sort();
  const bk = Object.keys(b).sort();
  return ak.length === bk.length && ak.every((k, i) => k === bk[i] && a[k] === b[k]);
};

const sameList = (a: string[], b: string[]): boolean =>
  a.length === b.length && a.every((v, i) => v === b[i]);

const sameWindow = (a: LimitRule["window"], b: LimitRule["window"]): boolean =>
  a.kind === b.kind && a.count === b.count && a.unit === b.unit
  && (a.anchor_zone ?? null) === (b.anchor_zone ?? null)
  && (a.anchor_reset_time ?? null) === (b.anchor_reset_time ?? null)
  && (a.anchor_day ?? null) === (b.anchor_day ?? null);

/** THE EXACT FOLD PREDICATE - see the module doc. */
export function foldsInto(warn: LimitRule, enforcing: LimitRule): boolean {
  return warn.action === "warn"
    && enforcing.action !== "warn"
    && warn.amount === enforcing.amount
    && sameWindow(warn.window, enforcing.window)
    && sameRecord(warn.applies_when, enforcing.applies_when)
    && sameList(warn.count_by, enforcing.count_by)
    && warn.budget < enforcing.budget;
}

export interface RenderedRule {
  rule: LimitRule;
  /** The folded warn threshold, when a warn rule collapsed into this sentence. */
  warnAt?: number;
  /** The folded warn RULE - one thought, two rows: editing decomposes into both. */
  warnRuleId?: string;
}

/** Fold warn rules into their enforcing partners; each warn folds into at most one enforcer
 *  (the first match in list order) and everything unpaired renders as its own sentence. */
export function foldWarnPairs(list: LimitRule[]): RenderedRule[] {
  const foldedWarnIds = new Set<string>();
  const out: RenderedRule[] = [];
  for (const r of list) {
    if (r.action === "warn") continue;   // placed below, if unpaired
    const warn = list.find((w) => !foldedWarnIds.has(w.id) && foldsInto(w, r));
    if (warn) {
      foldedWarnIds.add(warn.id);
      out.push({ rule: r, warnAt: warn.budget, warnRuleId: warn.id });
    } else {
      out.push({ rule: r });
    }
  }
  for (const r of list) {
    if (r.action === "warn" && !foldedWarnIds.has(r.id)) out.push({ rule: r });
  }
  return out;
}

/** The projected per-user and per-key limits are ordinary rules pinned to one principal or one
 *  credential - an org with fifty users has around one hundred and fifty. They fold into
 *  expandable summaries; everything else renders as sentences. */
export function partitionPinned(list: LimitRule[]): {
  general: LimitRule[]; perUser: LimitRule[]; perKey: LimitRule[];
} {
  const general: LimitRule[] = [];
  const perUser: LimitRule[] = [];
  const perKey: LimitRule[] = [];
  for (const r of list) {
    if (r.applies_when["principal"]) perUser.push(r);
    else if (r.applies_when["credential"]) perKey.push(r);
    else general.push(r);
  }
  return { general, perUser, perKey };
}

export function distinctPinnedValues(list: LimitRule[], key: "principal" | "credential"): number {
  return new Set(list.map((r) => r.applies_when[key])).size;
}
