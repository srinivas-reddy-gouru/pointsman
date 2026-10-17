import { api } from "./api";

async function lookup<T>(kind: string, values: string[]): Promise<T[]> {
  const unique = [...new Set(values)]; const found: T[] = [];
  for (let i = 0; i < unique.length; i += 1000) {
    found.push(...await api<T[]>(`/admin/lookup/${kind}`, { method: "POST", body: unique.slice(i, i + 1000) }));
  }
  return found;
}
export const organizationNames = (names: string[]) => lookup<{ id: string; name: string }>("organizations", names);
export const accountNames = (names: string[]) => lookup<{ id: string; username: string }>("accounts", names);
