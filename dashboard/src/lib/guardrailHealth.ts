import { api } from "@/lib/api";

/**
 * GR-7 — the guardrail-health client + the one derived rule the page renders from. Reads
 * {@code GET /admin/ops/guardrails/health} (ADMIN-only; the 403 is the server's gate).
 *
 * The honesty contract, mirrored not softened:
 *   · failed_open and failed_closed are DIFFERENT INCIDENTS and arrive as separate fields at
 *     every level — this module deliberately exports NO helper that sums them; a total is a sin
 *     the wire refuses to invite and the page refuses to commit (the never-summed pin).
 *   · counts are cluster-wide audit rows (exact — the write is sampling-exempt by construction);
 *     latency percentiles are this-instance only. Both labels ride the wire in {@code scopes}
 *     and the page renders them rather than blurring two scopes into one.
 *   · p50/p99 are null until this instance has made a call — never a fabricated 0.
 */

export interface GuardrailDegradations {
  failed_open: number;
  failed_closed: number;
  open_via_monitor: number;
  open_via_override: number;
}

export interface GuardrailBucket {
  start: string;
  failed_open: number;
  failed_closed: number;
}

/** UX-1: per-action counts, split by stage — never merged across actions on the wire. */
export interface ActionStageCounts {
  input: number;
  output: number;
}

export interface GuardrailActivity {
  block: ActionStageCounts;
  flag: ActionStageCounts;
  redact: ActionStageCounts;
}

/** UX-1 (ruling B): attribution — which org, how many. Judgment stays the operator's. */
export interface OrgCount {
  tenant_id: string;
  count: number;
}

export interface GuardrailRuleHealth {
  name: string;
  stages: string[];
  order: number;
  enabled: boolean;
  mode: "enforce" | "monitor";
  external: boolean;
  fail_open_on_error: boolean;
  degradations: GuardrailDegradations;
  buckets: GuardrailBucket[];
  activity: GuardrailActivity;
  flag_attribution: OrgCount[];
  /** Ruling A: the earliest flag row in the window — "evidence since", NEVER a state-age claim.
   *  Null ⇔ no flags in this window. */
  earliest_flag: string | null;
}

export interface GuardrailLatencyRow {
  name: string;
  p50_ms: number | null;   // null ⇔ no calls on this instance yet — never a fabricated 0
  p99_ms: number | null;
  timeout_ms: number;
  scope: string;           // "instance" — the this-instance label, rendered not implied
}

export interface GuardrailHealthResponse {
  window_hours: number;
  bucket_hours: number;
  scopes: { counts: string; latency: string };
  rules: GuardrailRuleHealth[];
  latency: GuardrailLatencyRow[];
  summary: {
    rules_enabled: number;
    enforce: number;
    monitor: number;
    external_rules: number;
    events_open: number;
    events_closed: number;
  };
  /** UX-1: activity counts ride audit-sample-rate (degradations do NOT — recordAlways is
   *  sampling-exempt); "exact" wording may render ONLY when this is true. */
  audit_sample_rate: number;
  exact: boolean;
}

export const guardrailHealth = {
  get: (hours: number) =>
    api<GuardrailHealthResponse>(`/admin/ops/guardrails/health?hours=${hours}`),
};

// ── the derived rule (P6b chip doctrine: derived, not decorative, threshold visible) ──

/**
 * The storm predictor's threshold: when p99 latency is inside this fraction of the timeout
 * budget, tomorrow's failed-closed spike is predictable today. Exported so the caption SHOWS
 * the rule rather than asserting a vibe.
 */
export const LOW_HEADROOM_BELOW = 0.10;

/** Headroom = the fraction of the timeout budget left above p99; null when p99 is unknown. */
export function headroom(p99Ms: number | null, timeoutMs: number): number | null {
  if (p99Ms == null || timeoutMs <= 0) return null;
  return Math.max(0, 1 - p99Ms / timeoutMs);
}

/** The derived storm-predictor flag — true only when headroom is KNOWN and low. */
export function lowHeadroom(p99Ms: number | null, timeoutMs: number): boolean {
  const h = headroom(p99Ms, timeoutMs);
  return h != null && h < LOW_HEADROOM_BELOW;
}
