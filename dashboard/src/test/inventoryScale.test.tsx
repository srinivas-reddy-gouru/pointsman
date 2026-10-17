import { useState } from "react";
import { describe, it, expect } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { JevRankings } from "@/components/workspace/JevRankings";
import type { Model } from "@/lib/registry";

function Inventory({ items }: { items: string[] }) {
  const c = useCollection(items, s => s);
  return <><CollectionBrowser collection={c} label="inventory" /><ul>{c.visible.map(s => <li key={s}>{s}</li>)}</ul></>;
}
const inventory = Array.from({ length: 2000 }, (_, i) => `model-${String(i).padStart(4, "0")} provider-${i % 200}`);
describe("large inventories", () => {
  it("bounds rendered rows, searches beyond the first page and resets page on search", async () => {
    render(<Inventory items={inventory} />);
    expect(screen.getAllByRole("listitem")).toHaveLength(25);
    await userEvent.click(screen.getByRole("button", { name: "Next inventory page" }));
    expect(screen.getByText(inventory[25])).toBeInTheDocument();
    await userEvent.type(screen.getByRole("searchbox"), "model-1999 provider-199");
    expect(screen.getAllByRole("listitem")).toHaveLength(1);
    expect(screen.getByText(inventory[1999])).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Previous inventory page" })).toBeDisabled();
  });
  it("clamps the page after the inventory shrinks and handles empty results", async () => {
    const { rerender } = render(<Inventory items={inventory} />);
    await userEvent.click(screen.getByRole("button", { name: "Next inventory page" }));
    rerender(<Inventory items={["only"]} />);
    expect(screen.getByText("only")).toBeInTheDocument();
    await userEvent.type(screen.getByRole("searchbox"), "absent");
    expect(screen.queryAllByRole("listitem")).toHaveLength(0);
    expect(screen.getByText("No matches")).toBeInTheDocument();
  });
});
const models = inventory.map((_, i) => ({ id: String(i), model_id: `model-${String(i).padStart(4, "0")}`, provider_name: `provider-${i % 200}`, enabled: true }) as Model);
function Rankings() {
  const [rankings, setRankings] = useState<Record<string, string>>({});
  return <><JevRankings models={[...models, { ...models[1999], id: "duplicate", provider_name: "other" }]} rankings={rankings} onChange={setRankings} /><output aria-label="Draft">{JSON.stringify(rankings)}</output></>;
}
it("Jev searches 2000 models, deduplicates IDs and preserves independent task rankings", async () => {
  render(<Rankings />);
  expect(screen.getAllByRole("button", { name: /^Add model-/ })).toHaveLength(10);
  await userEvent.type(screen.getByRole("searchbox", { name: "Search Jev models" }), "model-1999");
  expect(screen.getAllByRole("button", { name: "Add model-1999 to code" })).toHaveLength(1);
  await userEvent.click(screen.getByRole("button", { name: "Add model-1999 to code" }));
  await userEvent.click(screen.getByRole("button", { name: "Select summarize task" }));
  await userEvent.click(screen.getByRole("button", { name: "Add model-1999 to summarize" }));
  expect(screen.getByLabelText("Draft")).toHaveTextContent('"code":"model-1999","summarize":"model-1999"');
  await userEvent.click(screen.getByRole("button", { name: "Remove model-1999 from summarize" }));
  expect(screen.getByLabelText("Draft")).toHaveTextContent('"code":"model-1999","summarize":""');
});
it("keeps rank order across pages and flags a disabled selected ID instead of dropping it", async () => {
  const ranked = Array.from({ length: 12 }, (_, i) => models[i].model_id).join(",");
  function Draft() {
    const [rankings, setRankings] = useState({ code: ranked });
    return <><JevRankings models={models.slice(1)} rankings={rankings} onChange={r => setRankings({ code: r.code })} /><output aria-label="Order">{rankings.code}</output></>;
  }
  render(<Draft />);
  expect(screen.getByText(/Unavailable or disabled/)).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Next ranked models page" }));
  await userEvent.click(screen.getByRole("button", { name: "Move model-0011 up in code" }));
  expect(screen.getByLabelText("Order").textContent?.endsWith("model-0009,model-0011,model-0010")).toBe(true);
  expect(screen.getByLabelText("Order").textContent?.startsWith("model-0000,")).toBe(true);
});
