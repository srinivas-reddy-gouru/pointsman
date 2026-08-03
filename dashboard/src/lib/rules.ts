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

export const rules = {
  list: (level: LimitLevel, id: string): Promise<LimitRule[]> =>
    level === "org"
      ? api<LimitRule[]>(`/admin/organizations/${id}/rules`)
      : api<LimitRule[]>(`/admin/apps/${id}/rules`),
};
