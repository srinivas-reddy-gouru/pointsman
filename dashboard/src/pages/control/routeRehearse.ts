import type { ConfigEntry, GroupValue } from "@/lib/control";
import {
  parseGroups, probeableHeaders, simulate, type SimRequest,
} from "@/pages/control/routeSim";
import { KNOWN_STRATEGIES, STRATEGY_ALIASES, STRATEGY_NAMES } from "@/pages/control/strategyCatalog";

/**
 * The rehearse engine: try a routing change before you make it.
 *
 * <h2>Why a sandbox and not a save button</h2>
 *
 * <p>Routing configuration is yaml - boot or refreshable, never live. The Routing page is
 * deliberately read-only for exactly that reason ("a text box on this page could accept your
 * change and the running gateway would carry on ignoring it"). That same fact is what makes
 * REHEARSAL the right tool here: a routing change means editing a file and refreshing a running
 * gateway, which is not a click-undo edit - so the place to discover it breaks a workload is
 * before the file is touched, not after. The draft lives only on this page, the diff says what
 * would move, and applying it is the file edit it always was.
 *
 * <h2>The two rules this module keeps</h2>
 *
 * <p><b>The draft never touches the wire objects.</b> The config entries come out of the query
 * cache, and their values are shared with every other consumer of that cache. {@link applyDraft}
 * deep-copies every group it changes; mutating a cached {@code GroupValue} would silently corrupt
 * the flow tab, the canvas, and every future render. The immutability test is the load-bearing
 * one.
 *
 * <p><b>The diff compares structure, never prose.</b> Both walkthroughs run through the same
 * {@code simulate}, and the comparison reads the sim's structured resolution - shortlist, strategy,
 * deterministic pick, rejection - not the step sentences. And it inherits the sim's refusals: a
 * weighted or measured pick has no deterministic winner, so two configs can differ in ways this
 * diff honestly calls "same shortlist, different rule" rather than pretending to know which
 * requests land where.
 */

/** The edits the sandbox supports - per group, plus nothing global (v1 keeps the surface small). */
export interface GroupDraft {
  /** A strategy name, or null for "use the default rule". Undefined = untouched. */
  strategy?: string | null;
  when?: string | null;
  downgrade_to?: string | null;
  /** By candidate index, matching the group's own order. */
  weights?: Record<number, number>;
}

export type Draft = Record<string, GroupDraft>;

/** The strategies a group can name - the ONE catalog's names, offered rather than free-typed. */
export const STRATEGIES: readonly string[] = STRATEGY_NAMES;

/**
 * The dropdown's options for a group whose saved strategy is `current`. The default-rule option
 * comes first (a group that names no rule is a real, common configuration), and a saved value
 * outside the catalog - a typo, or a rule this dashboard predates - is KEPT as a labelled option
 * rather than silently replaced by whatever the browser shows for an unmatched select. Editing a
 * weight must leave that value exactly as it was saved.
 */
export function strategyOptions(current: string | null | undefined): { value: string; label: string }[] {
  const options = [
    { value: "", label: "(the default rule)" },
    ...STRATEGY_NAMES.map((name) => ({ value: name, label: name })),
  ];
  if (current && STRATEGY_ALIASES[current]) {
    options.push({ value: current, label: `${current} (= ${STRATEGY_ALIASES[current]})` });
  } else if (current && !KNOWN_STRATEGIES.has(current)) {
    options.push({ value: current, label: `${current} (not a rule Pointsman has)` });
  }
  return options;
}

/**
 * The saved entries with the draft applied - as NEW objects, cache untouched.
 */
export function applyDraft(entries: ConfigEntry[], draft: Draft): ConfigEntry[] {
  return entries.map((e) => {
    const name = e.key.startsWith("pointsman.routing.groups.")
      ? e.key.replace("pointsman.routing.groups.", "")
      : null;
    const d = name ? draft[name] : undefined;
    if (!d) return e;
    const v = e.value as GroupValue;
    const value: GroupValue = {
      ...v,
      candidates: v.candidates.map((c, i) => ({
        ...c,
        weight: d.weights && i in d.weights ? d.weights[i] : c.weight,
      })),
      strategy: d.strategy !== undefined ? d.strategy : v.strategy,
      when: d.when !== undefined ? d.when : v.when,
      downgrade_to: d.downgrade_to !== undefined ? d.downgrade_to : v.downgrade_to,
    };
    return { ...e, value };
  });
}

export function isDraftEmpty(draft: Draft): boolean {
  return Object.values(draft).every((d) =>
    d.strategy === undefined && d.when === undefined && d.downgrade_to === undefined
    && (!d.weights || Object.keys(d.weights).length === 0));
}

/**
 * The standing probe set: one representative request per configured group, a plain-model probe
 * for the first model a group mentions, and the no-model request. Derived from the config so a
 * fresh page starts with probes that mean something HERE, not lorem - and fully editable, because
 * the operator knows their real traffic better than any derivation.
 */
export function defaultProbes(entries: ConfigEntry[]): SimRequest[] {
  const groups = parseGroups(entries);
  const probes: SimRequest[] = [];

  for (const g of groups.slice(0, 5)) {
    // A group with an equality-form condition gets a probe that satisfies it - the interesting
    // path. The bare-group probe below (via the first group) covers the condition-miss reading.
    const m = probeableHeaders([g]);
    probes.push({ model: g.name, headers: m.length > 0 ? { [m[0].header]: m[0].equals } : {} });
  }
  const firstModel = groups[0]?.value.candidates[0]?.model;
  if (firstModel) probes.push({ model: firstModel, headers: {} });
  probes.push({ model: "", headers: {} });
  return probes;
}

/** One probe's resolution, compressed to what a diff row can show. */
export interface Reading {
  kind: "refused" | "pick" | "choice" | "unknown";
  /** The row's short text: a model name, "refused", or "one of N via <rule>". */
  text: string;
}

export function readingOf(entries: ConfigEntry[], probe: SimRequest): Reading {
  const sim = simulate(entries, probe);
  const r = sim.resolution;
  if (sim.path.rejected) return { kind: "refused", text: "refused" };
  if (r.deterministicPick) return { kind: "pick", text: r.deterministicPick };
  if (r.shortlist.length > 1) {
    return {
      kind: "choice",
      text: `one of ${r.shortlist.length} via ${r.strategy ?? "the default rule"}`,
    };
  }
  if (r.shortlist.length === 1) return { kind: "pick", text: r.shortlist[0].model };
  return { kind: "unknown", text: "cannot be checked here" };
}

export interface DiffRow {
  probe: SimRequest;
  before: Reading;
  after: Reading;
  changed: boolean;
}

/** Severity for the row chip: a probe that becomes refused outranks one that merely moves. */
export function rowSeverity(row: DiffRow): "breaks" | "changes" | "same" {
  if (!row.changed) return "same";
  return row.after.kind === "refused" && row.before.kind !== "refused" ? "breaks" : "changes";
}

export function diffProbes(entries: ConfigEntry[], draft: Draft, probes: SimRequest[]): DiffRow[] {
  const drafted = applyDraft(entries, draft);
  return probes.map((probe) => {
    const before = readingOf(entries, probe);
    const after = readingOf(drafted, probe);
    return {
      probe, before, after,
      changed: before.kind !== after.kind || before.text !== after.text,
    };
  });
}

/** "chat-balanced + X-Task-Type: chat" - the probe named the way the reader assembled it. */
export function probeLabel(p: SimRequest): string {
  const headers = Object.entries(p.headers).map(([k, v]) => `${k}: ${v}`).join(", ");
  const model = p.model === "" ? "(no model named)" : p.model;
  const who = p.tenantEligibility === "allowed" ? " (tenant opted in)" : p.tenantEligibility === "denied" ? " (tenant not opted in)" : "";
  return (headers ? `${model} + ${headers}` : model) + who;
}
