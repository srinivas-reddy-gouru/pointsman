import { api } from "@/lib/api";

/**
 * P5a — the Control section's client. GET /admin/control/effective is the honest read
 * surface: every entry carries its provenance and the three-valued mutability column.
 * The design law the pages enforce: no editable control that lies — boot/refreshable/live
 * values render as VALUES with badges; editing exists only where the DB is truth.
 */

export type Mutability = "boot" | "refreshable" | "live";
export type Source = "yaml" | "default" | "env-override" | "runtime-holder";

export interface ConfigEntry {
  key: string;
  value: unknown;
  source: Source;
  mutability: Mutability;
  description: string;
}

export interface EffectiveConfig {
  routing: ConfigEntry[];
  guardrails: ConfigEntry[];
  budgets: ConfigEntry[];
  cache: ConfigEntry[];
}

export interface GroupValue {
  strategy: string | null;
  candidates: { provider: string; model: string; weight: number | null }[];
  downgrade_to: string | null;
  when: string | null;
  description: string | null;
  learned_weights: boolean | null;
  session_affinity?: boolean | null;
  /** what a bandit group optimises: "balanced" (the learner's blended reward) or "cost" (observed cost per completed
   *  call, in the gateway); null for every other strategy (16 Oct 2026) */
  objective?: "balanced" | "cost" | null;
}

/** UX-4 — one param's server-side declaration, made beside the rule's read path. The editor
 *  renders FROM this and the write path validates FROM this: the two consumers share one source
 *  and cannot disagree. `class: "boot"` means the server refuses writes (restart required);
 *  `secret` params carry presence only - the value is absent by construction. */
export interface ParamDescriptor {
  name: string;
  shape: "bounded_int" | "string_set" | "enum" | "bool" | "string" | "url";
  members?: string[] | null;
  min?: number | null;
  max?: number | null;
  class: "live" | "boot";
  clamp: "min" | "max" | "none" | "unruled" | "intersection";
  secret: boolean;
  present?: boolean | null;
}

/** P5b — a guardrail rule's DB-truth cheap facets (enabled/mode/params). Regex patterns are
 *  NOT writable here (gateway config in v1). */
export interface GuardrailWrite {
  enabled: boolean;
  mode: "enforce" | "monitor";
  params: Record<string, unknown>;
}

/** P5c — the operator's per-rule lever, ADMIN-only. Rides on the GLOBAL guardrail write.
 *  `locked` → tenants can't touch this rule; `tighten_only` (default) → tenants may only make it
 *  stricter; `tenant_may_relax` → the operator lets tenants override freely (even looser). */
export type TenantPolicy = "locked" | "tighten_only" | "tenant_may_relax";

export interface GuardrailWriteWithPolicy extends GuardrailWrite {
  tenant_policy?: TenantPolicy;
}

/** P5c — one facet's values (the tenant view shows global / tenant / effective side by side). */
export interface FacetView {
  enabled: boolean;
  mode: "enforce" | "monitor";
  params: Record<string, unknown>;
}

/** P5c — a rule as one org sees it: the operator's floor (global), the org's own override (or
 *  null), and the CLAMPED effective — computed through the same resolver the eval loop uses. */
export interface TenantRuleView {
  rule: string;
  stage: "input" | "output";
  order: number;
  tenant_policy: TenantPolicy;
  global: FacetView;
  tenant: FacetView | null;
  effective: FacetView;
  patterns_source: string | null;
}

/** The team screen's three-level row: the operator's floor, the org's row, the team's row
 *  (either may be null - absent rows inherit), the three-level effective, and WHICH LEVEL IS IN
 *  FORCE per facet - named by the SERVER from prefix folds of the resolver's own operators; the
 *  client never refolds (four declared operators re-implemented here would drift the first time
 *  one changed). */
export interface BindingView {
  enabled: "global" | "organization" | "team";
  mode: "global" | "organization" | "team";
  params: Record<string, "global" | "organization" | "team">;
}

export interface WorkspaceRuleView {
  rule: string;
  stage: "input" | "output";
  order: number;
  tenant_policy: TenantPolicy;
  global: FacetView;
  tenant: FacetView | null;
  group: FacetView | null;
  effective: FacetView;
  binding: BindingView;
  patterns_source: string | null;
}

/** P5c — the tenant write body. NO `tenant_policy`: the operator's lever is structurally absent
 *  here (the surface can't express it; the clamp is the real restrict-only boundary). */
export interface TenantGuardrailWrite {
  enabled: boolean;
  mode: "enforce" | "monitor";
  params: Record<string, unknown>;
}

// UX-3 — the dry-run trace: per-rule "would" verdicts, no side effects (the three guarantees
// are the SERVER's construction — the fine print renders them, the endpoint enforces them).
export interface DryRunRow {
  name: string;
  stage: string;
  order: number;
  effective_state: "off" | "monitor" | "enforce";
  saw: "original" | "transformed" | null;
  verdict: string;   // always would-tense, or: not reached · external — not evaluated · no response provided
}

// Phase 3 seam: a changed region in a transform's `text` (start inclusive, end exclusive).
// The server derives these by DIFFING the flowing text before/after the mutator applied, so
// the claim they carry is "this region changed" - never "this is what the rule matched"
// (rules do not expose match offsets; the PII engine seam is deliberately not span-level).
// Absent/null on gateways that predate the seam - the panel then renders the plain text it
// always did, and never diffs client-side to fill the gap.
export interface TransformSpan {
  start: number;
  end: number;
}

export interface DryRunTransform {
  after: string;
  stage: string;
  text: string;
  spans?: TransformSpan[] | null;
}

export interface DryRunResponse {
  rows: DryRunRow[];
  transforms: DryRunTransform[];
}

// Phase 3 FE - the cache pair-probe (POST /admin/cache/probe): two texts in, tier verdict +
// similarity + threshold out, computed by the gateway's own embedder and verifier. The wire
// shape is the backend seam's contract; a gateway that does not serve it yet answers 404 and
// the panel says so - it never simulates a similarity client-side (routeSim's founding rule).
// `outcome` uses the X-Cache-Semantic header's own tokens; every number after a fired gate is
// null, never invented. `gated_text` names WHICH text fired a gate: "a" is the incoming
// request (read gate), "b" the stored entry (write gate).
export interface CacheProbeSemantic {
  outcome: "consulted" | "skipped-short" | "skipped-window" | "unready";
  gated_text: "a" | "b" | null;
  similarity: number | null;
  clears_threshold: boolean | null;
  verifier_accepts: boolean | null;
  would_hit: boolean | null;
}

// Phase 3 FE - the routing explain (GET /admin/routing/explain): the fallback ladder explained
// by the ENGINE itself - the walk's own rung derivation, live breaker/cooldown reads per entry,
// and a down-hypothesis composed server-side into each entry's `standing`. `view` discloses the
// basis (serviceable = the anonymous allow set, the catalog page's own nuance). A gateway that
// does not serve it answers 404 and the panel falls back to the labeled registry mirror - it
// never blends the two or upgrades the mirror's claims.
export interface ExplainEntry {
  provider: string;
  model: string;
  deployment: string;
  breaker: string;              // the live R4j state name, reported raw (CLOSED, OPEN, ...)
  on_cooldown: boolean;
  hypothetically_down: boolean;
  standing: boolean;            // the server's composed verdict - never recomputed client-side
}

export interface ExplainRung {
  label: string;                // "1" | "1.5" | "2" | "3" | "4" | "5" - the ladder's own numbering
  name: string;
  allowed: boolean;             // a config-forbidden tier rung rides the wire marked, never hidden
  entries: ExplainEntry[];
}

export interface RoutingExplainResponse {
  model: string;
  view: string;                 // "serviceable"
  down_hypothesis: string[];
  reaches_rung: string | null;
  exhausted: boolean;
  rungs: ExplainRung[];
}

export interface CacheProbeResponse {
  cache_enabled: boolean;
  identical: boolean;   // byte-identical -> L1 serves (under an identical contract)
  threshold: number;
  verification: string; // none | lexical | custom
  embedder: string;     // the live embedder fingerprint (vector-space identity)
  semantic: CacheProbeSemantic;
}

export const control = {
  effective: () => api<EffectiveConfig>("/admin/control/effective"),
  updateGuardrail: (ruleKey: string, body: GuardrailWriteWithPolicy) =>
    api<void>(`/admin/control/guardrails/${ruleKey}`, { method: "PUT", body }),
  dryRun: (messages: { role: string; content: string }[], responseText?: string) =>
    api<DryRunResponse>("/admin/guardrails/dry-run", {
      method: "POST", body: { messages, response_text: responseText || undefined },
    }),
  cacheProbe: (textA: string, textB: string) =>
    api<CacheProbeResponse>("/admin/cache/probe", {
      method: "POST", body: { text_a: textA, text_b: textB },
    }),
  routingExplain: (model: string, down: string[]) =>
    api<RoutingExplainResponse>(`/admin/routing/explain?model=${encodeURIComponent(model)}`
      + (down.length > 0 ? `&down=${down.map(encodeURIComponent).join(",")}` : "")),

  // P5c — the tenant surface (own-org for a TENANT_ADMIN; any org for ADMIN)
  tenantGuardrails: (orgId: string) =>
    api<TenantRuleView[]>(`/admin/control/guardrails/tenant?org=${orgId}`),
  workspaceGuardrails: (workspaceId: string) =>
    api<WorkspaceRuleView[]>(`/admin/control/guardrails/workspace-effective?workspace=${workspaceId}`),
  updateWorkspaceGuardrail: (ruleKey: string, workspaceId: string, body: TenantGuardrailWrite) =>
    api<void>(`/admin/control/guardrails/${ruleKey}/workspace?workspace=${workspaceId}`,
      { method: "PUT", body }),
  updateTenantGuardrail: (ruleKey: string, orgId: string, body: TenantGuardrailWrite) =>
    api<void>(`/admin/control/guardrails/${ruleKey}/tenant?org=${orgId}`, { method: "PUT", body }),
};
