import { beforeEach, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import GroupBuilder from "@/pages/control/GroupBuilder";
import { models, groupDrafts } from "@/lib/registry";
vi.mock("@/lib/registry", () => ({ models: { page: vi.fn() }, groupDrafts: { references: vi.fn(), validate: vi.fn() } }));
function mount() { render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } })}><MemoryRouter><GroupBuilder entries={[]} /></MemoryRouter></QueryClientProvider>); }
beforeEach(() => {
  vi.resetAllMocks();
  const model = { id: "m1", provider_name: "provider", model_id: "model", enabled: true };
  vi.mocked(models.page).mockResolvedValue({ items: [model], total: 1 } as Awaited<ReturnType<typeof models.page>>);
  vi.mocked(groupDrafts.references).mockResolvedValue([model]);
  vi.mocked(groupDrafts.validate).mockResolvedValue({ models: [model], errors: [] });
});
it("requires a valid selection and review before export, invalidating review after an edit", async () => {
  mount();
  const candidate = await screen.findByLabelText("provider / model");
  expect(screen.getByRole("button", { name: "Review configuration" })).toBeDisabled();
  await userEvent.type(screen.getByLabelText("Group name"), "support");
  await userEvent.click(candidate);
  expect(screen.queryByRole("button", { name: "Download group draft" })).not.toBeInTheDocument();
  await waitFor(() => expect(screen.getByRole("button", { name: "Review configuration" })).toBeEnabled());
  await userEvent.click(screen.getByRole("button", { name: "Review configuration" }));
  expect((screen.getByLabelText("Group configuration") as HTMLTextAreaElement).value).toContain("NOT APPLIED");
  expect(screen.getByRole("button", { name: "Download group draft" })).toBeEnabled();
  await userEvent.type(screen.getByLabelText("Description"), "Updated purpose");
  expect(screen.queryByRole("button", { name: "Download group draft" })).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: /activate|save/i })).not.toBeInTheDocument();
});
it("blocks review when the provider registry cannot be verified", async () => {
  vi.mocked(models.page).mockRejectedValue(new Error("offline"));
  mount();
  await screen.findByText("Could not verify the registry for this draft");
  await userEvent.type(screen.getByLabelText("Group name"), "support");
  expect(screen.getByRole("button", { name: "Review configuration" })).toBeDisabled();
  expect(screen.queryByLabelText("provider / model")).not.toBeInTheDocument();
});

it("16 Oct 2026: the objective choice appears only for the bandit strategy and reaches the draft", async () => {
  mount();
  const candidate = await screen.findByLabelText("provider / model");
  expect(screen.queryByTestId("objective-choice")).not.toBeInTheDocument();
  await userEvent.type(screen.getByLabelText("Group name"), "cheap");
  await userEvent.click(candidate);
  await userEvent.selectOptions(screen.getByLabelText("Selection strategy"), "bandit");
  expect(screen.getByTestId("objective-choice")).toBeInTheDocument();
  await userEvent.click(screen.getByText("Lowest cost"));
  expect(screen.getByText(/Quality is not measured/)).toBeInTheDocument();
  await waitFor(() => expect(screen.getByRole("button", { name: "Review configuration" })).toBeEnabled());
  await userEvent.click(screen.getByRole("button", { name: "Review configuration" }));
  expect((screen.getByLabelText("Group configuration") as HTMLTextAreaElement).value).toContain("objective: cost");
});
it("restores every member and cost objective, and an unavailable hidden member blocks the complete export", async () => {
  const refs=Array.from({length:31},(_,i)=>({id:`m${i}`,provider_name:"provider",model_id:`model-${i}`,enabled:true}));
  vi.mocked(groupDrafts.references).mockResolvedValue(refs);
  vi.mocked(groupDrafts.validate).mockResolvedValue({models:refs,errors:["A selected provider/model is missing or disabled"]});
  const draft={name:"restored",strategy:"bandit",objective:"cost",description:"whole draft",when:"",downgradeTo:"",learnedWeights:false,sessionAffinity:true,candidates:Array.from({length:32},(_,i)=>({modelId:`m${i}`,weight:"1"}))};
  const file=new File(["synthetic"],"group.json",{type:"application/json"});
  Object.defineProperty(file,"text",{value:async()=>JSON.stringify({schema:"pointsman-group-draft/v1",draft})});
  mount();
  await userEvent.upload(screen.getByLabelText("Restore a local draft"),file);
  await waitFor(()=>expect(groupDrafts.validate).toHaveBeenCalledWith(expect.objectContaining({objective:"cost",candidates:expect.arrayContaining([{modelId:"m31",weight:"1"}])})));
  expect(screen.getByRole("radio",{name:"Lowest cost"})).toBeChecked();
  expect(screen.getByRole("button",{name:"Review configuration"})).toBeDisabled();
  expect(screen.queryByRole("button",{name:"Download group draft"})).not.toBeInTheDocument();
  await userEvent.click(screen.getByRole("button",{name:"Next selected group members page"}));
  expect(screen.getByText(/Unavailable registration m31/)).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button",{name:"Remove registration m31"}));
  vi.mocked(groupDrafts.validate).mockResolvedValue({models:refs,errors:[]});
  await waitFor(()=>expect(screen.getByRole("button",{name:"Review configuration"})).toBeEnabled());
  await userEvent.click(screen.getByRole("button",{name:"Review configuration"}));
  const yaml=(screen.getByLabelText("Group configuration") as HTMLTextAreaElement).value;
  expect(yaml).toContain("objective: cost");
  expect(yaml).toContain("model-0");expect(yaml).toContain("model-30");expect(yaml).not.toContain("m31");
});
