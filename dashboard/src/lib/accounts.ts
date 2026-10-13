import { api } from "@/lib/api";

/** A control-plane login (admin_accounts) - NOT a data-plane hierarchy user. */
export interface Account {
  id: string;
  username: string;
  role: string;
  enabled: boolean;
  org_id?: string | null;
}

export const accounts = {
  /** Operator-only read (403 for tenant roles) - callers must degrade honestly. */
  list: () => api<Account[]>("/admin/users"),
  page: (page: number, size: number, search: string) =>
    api<{ items: Account[]; total_items: number; page: number; size: number }>(
      `/admin/users/page?${new URLSearchParams({ page: String(page), size: String(size), search })}`,
    ).then(p => ({ ...p, total: p.total_items })),
  update: (id: string, change: { enabled?: boolean; password?: string }) =>
    api<Account>(`/admin/users/${encodeURIComponent(id)}`, { method: "PATCH", body: change }),
};
