import { api } from "@/lib/api";

/**
 * Quality-guarded routing's admin surface (/admin/quality). Every call is authorized on the server, in the handler;
 * this client only shapes requests. Field names mirror the server (snake_case) so nothing is renamed in transit.
 */

export interface QualifiedEntry {
  model: string;
  model_version: string;
  epoch_id: string;
  evidence_expires_at: string;
  state: "qualified" | "stale";
}

export interface QualityProfileStatus {
  id: string;
  group: string;
  default_for_group: boolean;
  rubric: string;
  baseline_chain: string[];
  baseline_evidence: "qualified" | "baseline_unqualified";
  orgs: "all" | string[];
  task_source: string;
  exploration_epsilon: number;
  /** how the profile chooses among its qualified models (16 Oct 2026): cheapest (declared price), bandit, or cost */
  selection?: "cheapest" | "bandit" | "cost";
  /** with selection: cost, stop choosing a model whose quality labels confidently fall below this; null = none */
  feedback_floor?: number | null;
  qualified: QualifiedEntry[];
  qualified_total?: number; policy_version?: number;
}

export interface CascadeStatus {
  enabled: boolean;
  groups: string[];
  verifier: string | null;
  check: "format";
  semantic_verification: "not_implemented";
  evidence: string;
}

export interface QualityStatus {
  enabled: boolean;
  policy_loaded: boolean;
  last_problem: string | null;
  cascade?: CascadeStatus;
  policy_version?: number;
  policy_expires_at?: string;
  policy_expired?: boolean;
  profiles?: QualityProfileStatus[];
}

export interface CandidateVerdict {
  verdict: "QUALIFIED" | "REJECTED" | "INSUFFICIENT" | "INCOMPLETE";
  reasons: string[];
}

export interface QualityEpoch {
  id: string;
  profile_id: string;
  status: "REGISTERED" | "ADJUDICATED";
  spec_sha256: string;
  illustrative: boolean;
  respecified_after_look: boolean;
  registered_at: string;
  adjudicated_at: string | null;
  result_status: string | null;
  /** the spec's tail-latency gate (16 Oct 2026); null = the spec gates on quality only */
  latency_gate_status?: "declared" | "none" | "unknown";
  latency_gate?: { quantile: number | null; ratio_max: number | null; max_ms: number | null } | null;
  result?: { status: string; refusal: string | null; candidates: Record<string, CandidateVerdict> } | null;
}

export interface PolicyVersion {
  version: number;
  status: "ACTIVE" | "SUPERSEDED";
  document_sha256: string;
  expires_at: string;
  created_at: string;
  created_by: string;
  reason: string;
  rollback_of: number | null;
}

export interface PolicyPreview {
  valid: boolean;
  errors: string[];
  warnings: string[];
  activeVersion: number | null;
  diff: Record<string, { added_qualified: string[]; removed_qualified: string[]; baseline: string;
    baseline_changed: boolean; new_profile: boolean }>;
}

export interface AuxStatus {
  enabled: boolean;
  state?: string;
  account_id?: string;
  calls_used?: number;
  max_calls?: number;
  spent_micros?: number;
  reserved_micros?: number;
  unknown_exposure_micros?: number;
  max_spend_micros_including_reserved_and_unknown?: number;
  max_unknown_micros?: number;
  max_attempt_micros?: number;
  bounded_adapters?: string[];
  in_flight?: number;
  fenced?: boolean;
  fence_reason?: string | null;
  billing_owner?: string;
}

export interface AuditStatus {
  enabled: boolean;
  sample_rate: number;
  queued: number | null;
  dropped_since_process_start: number | null;
  jobs_by_status: Record<string, number>;
}

async function historyPage<T>(path: string, page: number, size: number, search: string) {
  const response = await api<{ items: T[]; total_items: number }>(
    `${path}/page?${new URLSearchParams({ page: String(page), size: String(size), search })}`);
  return { ...response, total: response.total_items };
}

export const quality = {
  profilePage:(page:number,size:number,search:string)=>api<{items:QualityProfileStatus[];total:number}>(`/admin/quality/profiles/page?${new URLSearchParams({page:String(page),size:String(size),search})}`),
  qualifiedPage:(id:string,version:number,page:number,size:number,search:string)=>api<{items:QualifiedEntry[];total:number}>(`/admin/quality/profiles/qualified/page?${new URLSearchParams({id,version:String(version),page:String(page),size:String(size),search})}`),
  epochPage: (page: number, size: number, search: string) => historyPage<QualityEpoch>("/admin/quality/epochs", page, size, search),
  versionPage: (page: number, size: number, search: string) => historyPage<PolicyVersion>("/admin/quality/policy/versions", page, size, search),
  status: () => api<QualityStatus>("/admin/quality/status/summary"),
  epochs: () => api<QualityEpoch[]>("/admin/quality/epochs?limit=50"),
  epoch: (id: string) => api<QualityEpoch>(`/admin/quality/epochs/${encodeURIComponent(id)}`),
  versions: () => api<PolicyVersion[]>("/admin/quality/policy/versions?limit=50"),
  preview: (draft: unknown) => api<PolicyPreview>("/admin/quality/policy/preview", { method: "POST", body: draft }),
  promote: (document: unknown, expected_version: number | null, reason: string) =>
    api<PolicyVersion>("/admin/quality/policy/promote", { method: "POST", body: { document, expected_version, reason } }),
  rollback: (target_version: number, expected_version: number | null, drop_expired: boolean, reason: string) =>
    api<PolicyVersion>("/admin/quality/policy/rollback",
      { method: "POST", body: { target_version, expected_version, drop_expired, reason } }),
  auxiliary: () => api<AuxStatus>("/admin/quality/auxiliary"),
  audit: () => api<AuditStatus>("/admin/quality/audit"),
};

/** Micro-USD to a dollar string; null/undefined stays "unknown", never $0. */
export function microsToUsd(micros: number | null | undefined): string {
  if (micros === null || micros === undefined) return "unknown";
  return `$${(micros / 1_000_000).toFixed(4)}`;
}
