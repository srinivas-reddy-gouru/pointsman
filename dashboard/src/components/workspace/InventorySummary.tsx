import { CircleDashed, Layers3 } from "lucide-react";

/** Values are supplied by the owning page's fetched inventory, never a demo counter. */
export function InventorySummary({ items }: { items: { label: string; value: string | number; note: string }[] }) {
  return <dl className="inventory-summary">{items.map((item, i) => <div key={item.label} className="inventory-stat">
    <div className="flex items-center justify-between"><dt>{item.label}</dt>{i === 0 ? <Layers3 className="size-4" aria-hidden /> : <CircleDashed className="size-4" aria-hidden />}</div>
    <dd className="inventory-value">{item.value}</dd><p>{item.note}</p>
  </div>)}</dl>;
}

export function EntityMark({ name }: { name: string }) {
  return <span className="entity-mark" aria-hidden>{name.replace(/[^a-z0-9]/gi, "").slice(0, 2).toUpperCase() || "AI"}</span>;
}
