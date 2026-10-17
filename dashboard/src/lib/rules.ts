import { api } from "@/lib/api";
import type { LimitLevel } from "@/lib/hierarchy";

/**
 * The rules door's read client (list only - this page is read-only; saying rules is the next
 * commit). Doors exist at the two group scopes, org and app; user and key levels have no door,
 * and the rules section simply does not render there.
 */

export interface RuleWindow {
  kind: "rolling" | "calendar";
  count: number;
  unit: string;               // "minute" | "hour" | "day" | "week" | "month" | "year"
  anchor_zone?: string | null;
  anchor_reset_time?: string | null;
  anchor_day?: number | null;
}

export interface LimitRule {
  id: string;
  applies_when: Record<string, string>;
  count_by: string[];
  amount: string;             // "requests" | "tokens" | "input_tokens" | "output_tokens" | "cost"
  budget: number;
  window: RuleWindow;
  action: string;             // "warn" | "throttle" | "degrade" | "block" | "halt_session"
  action_duration_seconds?: number | null;
  degrade_to?: string | null;
  inherited: boolean;
  from?: string | null;       // the scope an inherited rule comes from ("org" | "root")
  composes_with?: string | null;   // the BINDING composable ancestor rule's id (server-identified)
}

/** A rule as the form says it: the create/update body (the door supplies id and scope). */
export interface RuleWrite {
  applies_when?: Record<string, string>;
  count_by?: string[];
  amount: string;
  budget: number;
  window: RuleWindow;
  action: string;
  action_duration_seconds?: number | null;
  degrade_to?: string | null;
}

const base = (level: LimitLevel, id: string): string =>
  level === "org" ? `/admin/organizations/${id}/rules` : `/admin/apps/${id}/rules`;

export const rules = {
  page: (level: LimitLevel, id: string, page: number, size: number, search: string) =>
    api<{ items: LimitRule[]; total: number; references: LimitRule[] }>(`${base(level,id)}/page?${new URLSearchParams({ page: String(page), size: String(size), search })}`),
  list: (level: LimitLevel, id: string): Promise<LimitRule[]> =>
    api<LimitRule[]>(base(level, id)),
  create: (level: LimitLevel, id: string, body: RuleWrite): Promise<LimitRule> =>
    api<LimitRule>(base(level, id), { method: "POST", body }),
  update: (level: LimitLevel, id: string, ruleId: string, body: RuleWrite): Promise<LimitRule> =>
    api<LimitRule>(`${base(level, id)}/${ruleId}`, { method: "PUT", body }),
  remove: (level: LimitLevel, id: string, ruleId: string): Promise<void> =>
    api<void>(`${base(level, id)}/${ruleId}`, { method: "DELETE" }),
};
