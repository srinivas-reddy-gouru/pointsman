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

export const scopes = {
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
  preview: (scopeId: string) => api<LimitsPreview>(`/admin/scopes/${scopeId}/limits/preview`),
};
