import { accounts } from "@/lib/accounts";
import { RemoteSelect } from "./RemoteSelect";
export function AccountPicker({ value, onChange, label = "Account", id }: { value: string; onChange: (value: string) => void; label?: string; id?: string }) {
  return <RemoteSelect scope={["account-choices"]} label={label} id={id} value={value} onChange={onChange}
    load={async (page, size, search) => { const p = await accounts.page(page, size, search); return { total: p.total, items: p.items.map(a => ({ value: a.id, label: `${a.username}${a.enabled ? "" : " (disabled)"}` })) }; }} />;
}
