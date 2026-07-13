import { api } from "@/lib/api";

/**
 * P5a — the Control section's client. GET /admin/control/effective is the honest read
 * surface: every entry carries its provenance and the three-valued mutability column.
 * The design law the pages enforce: no editable control that lies — boot/refreshable/live
 * values render as VALUES with badges; editing exists only where the DB is truth.
 */

export type Mutability = "boot" | "refreshable" | "live";
export type Source = "yaml" | "default" | "env-override";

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
}

/** P5b — a guardrail rule's DB-truth cheap facets (enabled/mode/params). Regex patterns are
 *  NOT writable here (gateway config in v1). */
export interface GuardrailWrite {
  enabled: boolean;
  mode: "enforce" | "monitor";
  params: Record<string, unknown>;
}

export const control = {
  effective: () => api<EffectiveConfig>("/admin/control/effective"),
  updateGuardrail: (ruleKey: string, body: GuardrailWrite) =>
    api<void>(`/admin/control/guardrails/${ruleKey}`, { method: "PUT", body }),
};
