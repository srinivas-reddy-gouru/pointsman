import { api, type WorkspaceRole } from "@/lib/api";
export interface Membership {
  id: string;
  account_id: string;
  workspace_id: string;
  workspace_role: WorkspaceRole;
  created_at: string;
}
const path = (id: string) => `/admin/apps/${encodeURIComponent(id)}/members`;
export const memberships = {
  page: (app: string, page: number, size: number, search: string) => api<{ items: Membership[]; total_items: number }>(
    `${path(app)}/page?${new URLSearchParams({ page: String(page), size: String(size), search })}`).then(p => ({ ...p, total: p.total_items })),
  list: (app: string) => api<Membership[]>(path(app)),
  add: (app: string, account: string, role: WorkspaceRole) =>
    api<Membership>(path(app), {
      method: "POST",
      body: { account_id: account, workspace_role: role },
    }),
  remove: (app: string, account: string) =>
    api<void>(`${path(app)}/${encodeURIComponent(account)}`, {
      method: "DELETE",
    }),
};
