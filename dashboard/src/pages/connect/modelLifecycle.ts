import type { Lifecycle, Model, ModelRequest } from "@/lib/registry";

/**
 * The REQ-REG lifecycle rules, enforced CLIENT-SIDE so the UI never eats a raw
 * 400 (the brief's rule). Pure + exported so it's unit-tested directly:
 *
 *  · lifecycle absent reads as ACTIVE (the column default);
 *  · updating a non-ACTIVE row must SEND its lifecycle (REQ-REG-03 monotonicity
 *    — omitting it would read as an ACTIVE regression the server refuses);
 *  · DEPRECATED requires retirement_date (REQ-REG-04);
 *  · RETIRED requires a valid non-RETIRED successor_model OR no_successor_ack.
 *
 * The server enforces all of this too — this is a friendlier front door, not
 * the gate.
 */

export interface ModelDraft {
  provider_name: string;
  model_id: string;
  aliases: string;          // comma/space separated in the form
  input_per1k: string;
  output_per1k: string;
  /** Prompt-cache rates. Blank means UNDECLARED, which is not the same as free: the gateway
   *  falls back to the full input rate for cached tokens, so leaving these empty overstates
   *  cost and leaves the router unable to tell a cache-heavy model from a cold one. */
  cache_read_per1k: string;
  cache_write_per1k: string;
  context_window: string;
  max_output: string;
  fallback_model: string;
  /**
   * NO UI control (resolution never reads per-model regexes — D-S3-1, "no
   * fuzzy matching"). Kept in the draft as an invisible PASSTHROUGH: the
   * server's PUT is a full-replace, so an edit that omitted this would
   * silently wipe the stored column. fromModel fills it; nothing edits it.
   */
  tags: string;
  lifecycle: Lifecycle;
  retirement_date: string;  // yyyy-mm-dd
  successor_model: string;
  no_successor_ack: boolean;
  enabled: boolean;
}

export interface Validation {
  ok: boolean;
  errors: Partial<Record<"retirement_date" | "successor_model" | "lifecycle", string>>;
}

/**
 * @param editingNonActive — true when editing a row whose CURRENT lifecycle is
 *   not ACTIVE; the draft must then carry a lifecycle (REQ-REG-03).
 */
export function validateLifecycle(draft: ModelDraft, editingNonActive: boolean): Validation {
  const errors: Validation["errors"] = {};

  if (draft.lifecycle === "DEPRECATED" && !draft.retirement_date.trim()) {
    errors.retirement_date = "A deprecated model needs a retirement date.";
  }
  if (draft.lifecycle === "RETIRED" && !draft.successor_model.trim() && !draft.no_successor_ack) {
    errors.successor_model = "A retired model needs a successor - or acknowledge it has none.";
  }
  // REQ-REG-03: guard against silently regressing a non-ACTIVE row to ACTIVE.
  if (editingNonActive && draft.lifecycle === "ACTIVE") {
    errors.lifecycle = "This model isn't active - re-activating is a deliberate change; pick its real lifecycle.";
  }

  return { ok: Object.keys(errors).length === 0, errors };
}

const parseList = (s: string, sep: RegExp) => s.split(sep).map((x) => x.trim()).filter(Boolean);
const parseNum = (s: string): number | null => (s.trim() === "" ? null : Number(s));

/** Draft → the snake_case wire request. Always sends lifecycle (never omits it). */
export function draftToRequest(draft: ModelDraft): ModelRequest {
  return {
    provider_name: draft.provider_name,
    model_id: draft.model_id.trim(),
    aliases: parseList(draft.aliases, /[,\s]+/),
    input_per1k: parseNum(draft.input_per1k),
    output_per1k: parseNum(draft.output_per1k),
    cache_read_per1k: parseNum(draft.cache_read_per1k),
    cache_write_per1k: parseNum(draft.cache_write_per1k),
    context_window: parseNum(draft.context_window),
    max_output: parseNum(draft.max_output),
    fallback_model: draft.fallback_model.trim() || null,
    tags: parseList(draft.tags, /[,\s]+/),
    lifecycle: draft.lifecycle,
    retirement_date: draft.retirement_date.trim() ? new Date(draft.retirement_date).toISOString() : null,
    successor_model: draft.successor_model.trim() || null,
    no_successor_ack: draft.no_successor_ack,
    enabled: draft.enabled,
  };
}

export function emptyModelDraft(providerName: string): ModelDraft {
  return {
    provider_name: providerName, model_id: "", aliases: "", input_per1k: "", output_per1k: "",
    cache_read_per1k: "", cache_write_per1k: "",
    context_window: "", max_output: "", fallback_model: "", tags: "",
    lifecycle: "ACTIVE", retirement_date: "", successor_model: "", no_successor_ack: false,
    enabled: true,
  };
}

export function fromModel(m: Model): ModelDraft {
  return {
    provider_name: m.provider_name, model_id: m.model_id,
    aliases: (m.aliases ?? []).join(", "),
    input_per1k: m.input_per1k?.toString() ?? "", output_per1k: m.output_per1k?.toString() ?? "",
    cache_read_per1k: m.cache_read_per1k?.toString() ?? "",
    cache_write_per1k: m.cache_write_per1k?.toString() ?? "",
    context_window: m.context_window?.toString() ?? "", max_output: m.max_output?.toString() ?? "",
    fallback_model: m.fallback_model ?? "",
    tags: (m.tags ?? []).join(", "),
    lifecycle: m.lifecycle ?? "ACTIVE",
    retirement_date: m.retirement_date ? m.retirement_date.slice(0, 10) : "",
    successor_model: m.successor_model ?? "", no_successor_ack: false,
    enabled: m.enabled,
  };
}

/** The cost preview: ~$/day at 1k req, assuming a nominal 500 in / 500 out per call. */
export function dailyCostEstimate(inputPer1k: number | null, outputPer1k: number | null): number {
  const inP = inputPer1k ?? 0;
  const outP = outputPer1k ?? 0;
  const reqs = 1000;
  const tokensInK = 0.5; // 500 tokens = 0.5k
  return reqs * (inP * tokensInK + outP * tokensInK);
}
