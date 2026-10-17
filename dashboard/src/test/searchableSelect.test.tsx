import { useState } from "react";
import { describe, it, expect, vi, afterEach } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SearchableSelect } from "@/components/workspace/SearchableSelect";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useRegistryPage } from "@/lib/useRegistryPage";
import { KeyForm } from "@/pages/connect/KeyForm";
import { models, type RegistryPage } from "@/lib/registry";
const ids = Array.from({ length: 2000 }, (_, i) => `model-${String(i).padStart(4, "0")}`);
function withClient(ui: React.ReactNode) {
  return render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>{ui}</QueryClientProvider>);
}
afterEach(() => vi.unstubAllGlobals());

describe("large selectors", () => {
  it("bounds options and preserves a choice across filtering and keyboard selection", async () => {
    function Picker() {
      const [value, setValue] = useState(ids[0]);
      return <SearchableSelect label="Model choice" value={value} onChange={setValue} options={ids.map(id => ({ value: id, label: id }))} />;
    }
    render(<Picker />);
    expect(screen.getAllByRole("option")).toHaveLength(25);
    await userEvent.type(screen.getByRole("searchbox"), "1999");
    expect(screen.getByRole("combobox")).toHaveValue(ids[0]);
    expect(screen.getAllByRole("option")).toHaveLength(2);
    await userEvent.selectOptions(screen.getByRole("combobox"), ids[1999]);
    await userEvent.clear(screen.getByRole("searchbox"));
    expect(screen.getByRole("combobox")).toHaveValue(ids[1999]);
    expect(screen.getAllByRole("option")).toHaveLength(26);
    await userEvent.click(screen.getByRole("button", { name: "Next Model choice page" }));
    expect(screen.getByRole("combobox")).toHaveValue(ids[1999]);
  });

  it("retains an empty choice and the search control when the inventory shrinks", async () => {
    const options = [{ value: "", label: "No fallback" }, ...ids.map(id => ({ value: id, label: id }))];
    const { rerender } = render(<SearchableSelect label="Fallback" value="" onChange={() => {}} options={options} />);
    await userEvent.type(screen.getByRole("searchbox"), "1999");
    expect(screen.getByRole("combobox")).toHaveValue("");
    expect(screen.getByRole("option", { name: "No fallback" })).toBeInTheDocument();
    rerender(<SearchableSelect label="Fallback" value="" onChange={() => {}} options={options.slice(0, 2)} />);
    await userEvent.click(screen.getByRole("button", { name: "Clear search" }));
    expect(screen.getByRole("option", { name: ids[0] })).toBeInTheDocument();
  });

  it("key allowlist submits all selected models even when only the final page is visible", async () => {
    const fetch = vi.fn(async (url: string, init?: RequestInit) => {
      const query = new URL(url,"http://local").searchParams;
      if (url.includes("/catalog/page")) { const matches=ids.filter(id=>id.includes(query.get("search")??"")); const page=Number(query.get("page")??0),size=Number(query.get("size")??25); return new Response(JSON.stringify({items:matches.slice(page*size,(page+1)*size).map(id=>({id,object:"model"})),total:matches.length}),{status:200}); }
      if (url.includes("/catalog/lookup")) return new Response(JSON.stringify(JSON.parse(init!.body as string).map((id:string)=>({id,object:"model"}))),{status:200});
      return new Response(JSON.stringify({ id:"key-id",key:"test-only",allowed_models:JSON.parse(init!.body as string).allowed_models }),{status:201});
    });
    vi.stubGlobal("fetch", fetch);
    withClient(<KeyForm orgId="test-org" modelOptions={ids} onIssued={() => {}} onCancel={() => {}} />);
    await userEvent.click(screen.getByRole("button", { name: /^Service/ }));
    await userEvent.click(await screen.findByRole("button", { name: ids[0] }));
    await userEvent.type(screen.getByRole("searchbox", { name: "Search allowed models" }), "1999");
    await userEvent.click(await screen.findByRole("button", { name: ids[1999] }));
    await userEvent.click(screen.getByRole("button", { name: /Create key/ }));
    await waitFor(() => expect(fetch.mock.calls.filter(([url])=>url.includes("/keys"))).toHaveLength(1));
    const create = fetch.mock.calls.find(([url])=>url.includes("/keys"))!;
    expect(JSON.parse(create[1]!.body as string).allowed_models).toEqual([ids[0], ids[1999]]);
  });
});

it("uses server pages, resets the offset on search and ignores late responses", async () => {
  let resolveOld!: (value: RegistryPage<string>) => void;
  const load = vi.fn(async (page: number, size: number, search: string) => {
    if (search === "old") return new Promise<RegistryPage<string>>(resolve => { resolveOld = resolve; });
    const matches = search ? [search] : ids;
    return { items: matches.slice(page * size, (page + 1) * size), total: matches.length, page, size, modelCounts: {} };
  });
  function Page() {
    const c = useRegistryPage("test-page", load);
    return <><CollectionBrowser collection={c} label="remote" /><ul>{c.visible.map(id => <li key={id}>{id}</li>)}</ul></>;
  }
  withClient(<Page />);
  await screen.findByText(ids[0]);
  await userEvent.click(screen.getByRole("button", { name: "Next remote page" }));
  await screen.findByText(ids[25]);
  const input = screen.getByRole("searchbox");
  await userEvent.type(input, "old");
  await waitFor(() => expect(resolveOld).toBeDefined());
  expect(screen.getByRole("status")).toHaveTextContent("Reading inventory...");
  expect(screen.getByRole("status")).not.toHaveTextContent("No matches");
  await userEvent.clear(input); await userEvent.type(input, "new");
  await screen.findByText("new");
  resolveOld({ items: ["stale"], total: 1, page: 0, size: 25, modelCounts: {} });
  await waitFor(() => expect(load).toHaveBeenLastCalledWith(0, 25, "new"));
  expect(screen.queryByText("stale")).not.toBeInTheDocument();
  expect(screen.getByText("new")).toBeInTheDocument();
});

it("batches exact-ID validation without loading the registry or accepting a failed chunk", async () => {
  const fetch = vi.fn(async (_url: string, init: RequestInit) => new Response(JSON.stringify(JSON.parse(init.body as string)), { status: 200 }));
  vi.stubGlobal("fetch", fetch);
  expect(await models.availableIds([...ids, ids[0]])).toEqual(ids);
  expect(fetch).toHaveBeenCalledTimes(2);
  for (const [url, init] of fetch.mock.calls) {
    expect(url).toBe("/admin/registry/models/availability");
    expect(JSON.parse(init.body as string)).toHaveLength(1000);
  }
  fetch.mockReset();
  fetch.mockResolvedValueOnce(new Response(JSON.stringify(ids.slice(0, 1000)), { status: 200 }));
  fetch.mockResolvedValueOnce(new Response(JSON.stringify({ error: { message: "lookup unavailable" } }), { status: 503 }));
  await expect(models.availableIds(ids)).rejects.toThrow();
});

it("blocks a complete key write when an off-page selected model becomes unavailable",async()=>{
  const fetch=vi.fn(async(url:string,init?:RequestInit)=>{
    const query=new URL(url,"http://local").searchParams;
    if(url.includes("/catalog/page")){const matches=ids.filter(id=>id.includes(query.get("search")??""));return new Response(JSON.stringify({items:matches.slice(0,25).map(id=>({id,object:"model"})),total:matches.length}),{status:200});}
    if(url.includes("/catalog/lookup"))return new Response(JSON.stringify(JSON.parse(init!.body as string).filter((id:string)=>id!==ids[1999]).map((id:string)=>({id,object:"model"}))),{status:200});
    throw new Error("No key should be created");
  });vi.stubGlobal("fetch",fetch);
  withClient(<KeyForm orgId="org" modelOptions={[]} onIssued={()=>{}} onCancel={()=>{}}/>);
  await userEvent.click(screen.getByRole("button",{name:/^Service/}));
  await userEvent.click(await screen.findByRole("button",{name:ids[0]}));
  await userEvent.type(screen.getByRole("searchbox",{name:"Search allowed models"}),"1999");
  await userEvent.click(await screen.findByRole("button",{name:ids[1999]}));
  await userEvent.clear(screen.getByRole("searchbox",{name:"Search allowed models"}));
  await userEvent.click(screen.getByRole("button",{name:/Create key/}));
  await screen.findByText(/A selected model is unavailable/);
  expect(fetch.mock.calls.some(([url])=>url.includes("/keys"))).toBe(false);
});
