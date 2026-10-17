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

export async function userEmails(app: string, emails: string[]) {
  const unique=[...new Set(emails)]; const rows: {id:string;email:string}[]=[];
  for(let i=0;i<unique.length;i+=1000) rows.push(...await api<{id:string;email:string}[]>(`/admin/lookup/workspaces/${encodeURIComponent(app)}/users`,{method:"POST",body:unique.slice(i,i+1000)}));
  return rows;
}
