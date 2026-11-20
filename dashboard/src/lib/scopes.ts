/**
 * Arc A - the scope tree client. The tree is the first admin surface where the
 * scope model is the ONLY decider server-side (no old-world fallback), so every
 * refusal here is the tree speaking: 403 on a grant means the delegation rule
 * (you may grant only at or below your own strongest role, on your own path),
 * and 400 on create names either a sibling slug collision, the tenant wall, or
 * the configured depth policy.
 */
import { api } from "@/lib/api";

export type ScopeKind = "PLATFORM" | "TENANT" | "GROUP";
export type GrantRole = "OWNER" | "ADMIN" | "DEVELOPER" | "VIEWER";

export interface ScopeNode {
  id: string;
  kind: ScopeKind;
  name: string;
  slug: string;
  depth: number;
  status: string;
  children?: ScopeNode[];
}

export interface ScopeCreated {
  id: string;
  parent_id: string;
  kind: ScopeKind;
  name: string;
  slug: string;
  depth: number;
  depth_below_tenant?: number | null;
  status: string;
  /** The depth advisory, when the new scope sits above the designed-for depth. */
  warnings?: string[] | null;
}

export interface GrantRow {
  id: string;
  principal_id: string;
  scope_id: string;
  role: GrantRole;
  expires_at: string | null;
  granted_by: string | null;
  created_at: string;
}

export interface PreviewRule {
  applies_when?: string; count_by?: string;
  id: string;
  amount: string;
  value: string;
  window: string | null;
  action: string;
  subject: string;
}

export interface PreviewLevel {
  scope_id: string;
  kind: ScopeKind;
  name: string | null;
  depth: number;
  rules: PreviewRule[];
}

export interface PreviewBinding {
  amount: string;
  scope_id: string;
  rule_id: string;
  value: string;
  scope_name: string | null;
}

export interface LimitsPreview {
  levels: PreviewLevel[];
  binding: PreviewBinding[];
}

export interface PolicyRow {
  id: string;
  scope_id: string;
  subject_kind: "SCOPE" | "PRINCIPAL" | "CREDENTIAL";
  subject_id: string | null;
  key: string;
  value: string[];
  created_at: string;
}

export interface PolicyPreviewLevel {
  scope_id: string;
  name: string | null;
  kind: string | null;
  subject_kind: string;
  value: string[];
  removed: string[];
  binding: boolean;
}

export interface PolicyPreview {
  key: string;
  unrestricted: boolean;
  value: string[] | null;
  conflict_empty: boolean;
  levels: PolicyPreviewLevel[];
  /** FALSE until Arc D: the request path does not read the tree's policy yet. The server
   *  says so on the wire, and the page repeats it - never presents this as live enforcement. */
  enforced_on_request_path: boolean;
}

export const scopes = {
  grantPage: (id:string,page:number,size:number,search:string)=>api<{items:GrantRow[];total:number}>(`/admin/scopes/${id}/grants/page?${new URLSearchParams({page:String(page),size:String(size),search})}`),
  policyPage: (id:string,page:number,size:number,search:string)=>api<{items:Omit<PolicyRow,"value">[];total:number}>(`/admin/scopes/${id}/policy/page?${new URLSearchParams({page:String(page),size:String(size),search})}`),
  policyEntry: (id:string,policy:string)=>api<PolicyRow>(`/admin/scopes/${id}/policy/entry/${policy}`),
  rulePage: (id:string,page:number,size:number,search:string)=>api<{items:(PreviewRule&{scope_name:string})[];total:number}>(`/admin/scopes/${id}/rules/page?${new URLSearchParams({page:String(page),size:String(size),search})}`),
  children: (id: string, page: number, size: number, search: string) => api<{ items: ScopeNode[]; total_items: number }>(
    `/admin/scopes/${encodeURIComponent(id)}/children?${new URLSearchParams({ page: String(page), size: String(size), search, descendants: String(!!search.trim()) })}`)
    .then(p => ({ ...p, total: p.total_items })),
  path: (id: string) => api<ScopeNode[]>(`/admin/scopes/${encodeURIComponent(id)}/path`),

  root: () => api<ScopeCreated>("/admin/scopes/root"),
  tree: (id: string) => api<ScopeNode>(`/admin/scopes/${id}/tree`),
  create: (parentId: string, name: string, slug: string) =>
    api<ScopeCreated>("/admin/scopes", {
      method: "POST",
      body: { parent_id: parentId, name, slug },
    }),
  grants: (scopeId: string) => api<GrantRow[]>(`/admin/scopes/${scopeId}/grants`),
  grant: (scopeId: string, principalId: string, role: GrantRole) =>
    api<GrantRow>(`/admin/scopes/${scopeId}/grants`, {
      method: "POST",
      body: { principal_id: principalId, role },
    }),
  revoke: (grantId: string) =>
    api<void>(`/admin/scopes/grants/${grantId}`, { method: "DELETE" }),
  preview: (scopeId: string) => api<LimitsPreview>(`/admin/scopes/${scopeId}/limits/summary`),
  policy: (scopeId: string) => api<PolicyRow[]>(`/admin/scopes/${scopeId}/policy`),
  policyCreate: (scopeId: string, value: string[]) =>
    api<PolicyRow>(`/admin/scopes/${scopeId}/policy`, {
      method: "POST",
      body: { subject_kind: "SCOPE", key: "allowed_models", value },
    }),
  policyDelete: (scopeId: string, policyId: string) =>
    api<void>(`/admin/scopes/${scopeId}/policy/${policyId}`, { method: "DELETE" }),
  policyPreview: (scopeId: string) =>
    api<PolicyPreview>(`/admin/scopes/${scopeId}/policy/preview`),
};
