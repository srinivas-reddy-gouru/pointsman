import { hierarchy } from "@/lib/hierarchy";
import { RemoteSelect } from "./RemoteSelect";
export function OrganizationPicker({ value, onChange, label = "Organization", disabled, empty, testId }: {
  value: string; onChange: (value: string) => void; label?: string; disabled?: boolean; empty?: string; testId?: string;
}) {
  return <RemoteSelect testId={testId} scope={["organization-choices"]} label={label} value={value} onChange={onChange} disabled={disabled} empty={empty}
    load={async (page, size, search) => { const p = await hierarchy.orgs({ page, size, search }); return { total: p.total_items, items: p.items.map(o => ({ value: o.id, label: o.name })) }; }} />;
}
