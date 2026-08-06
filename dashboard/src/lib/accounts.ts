import { api } from "@/lib/api";

/** A control-plane login (admin_accounts) - NOT a data-plane hierarchy user. */
export interface Account {
  id: string;
  username: string;
  role: string;
  enabled: boolean;
}

export const accounts = {
  /** Operator-only read (403 for tenant roles) - callers must degrade honestly. */
  list: () => api<Account[]>("/admin/users"),
};
