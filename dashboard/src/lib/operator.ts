import { api } from "@/lib/api";
export interface AuditEvent { id: string; occurred_at: string; actor: string; action: string; target_type: string; target_id: string; detail: Record<string, unknown> }
export interface BudgetTrustRow { tag: string; generation: number; state: string; activation: string }
export const operator = {
  audit: ({ target, since, page }: { target: string; since: string; page: number }) => {
    const query = new URLSearchParams({ page: String(page), size: "50" });
    if (target) query.set("target", target);
    if (since) query.set("since", since);
    return api<AuditEvent[]>(`/admin/audit?${query}`);
  },
  attest: (tag: string, body: import("@/lib/recovery").Attestation) => api<{tag:string;generation:number}>(`/admin/budget/trust/${encodeURIComponent(tag)}/attest`, {method:"POST",body}),
  trust: () => api<BudgetTrustRow[]>("/admin/budget/trust"),
};
