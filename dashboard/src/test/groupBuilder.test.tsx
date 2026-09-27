import { beforeEach, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import GroupBuilder from "@/pages/control/GroupBuilder";
import { models, providers } from "@/lib/registry";
vi.mock("@/lib/registry", () => ({ models: { list: vi.fn() }, providers: { list: vi.fn() } }));
function mount() { render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } })}><MemoryRouter><GroupBuilder entries={[]} /></MemoryRouter></QueryClientProvider>); }
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(models.list).mockResolvedValue([{ id: "m1", provider_name: "provider", model_id: "model", enabled: true }] as Awaited<ReturnType<typeof models.list>>);
  vi.mocked(providers.list).mockResolvedValue([{ name: "provider", enabled: true }] as Awaited<ReturnType<typeof providers.list>>);
});
it("requires a valid selection and review before export, invalidating review after an edit", async () => {
  mount();
  const candidate = await screen.findByLabelText("provider / model");
  expect(screen.getByRole("button", { name: "Review configuration" })).toBeDisabled();
  await userEvent.type(screen.getByLabelText("Group name"), "support");
  await userEvent.click(candidate);
  expect(screen.queryByRole("button", { name: "Download group draft" })).not.toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Review configuration" }));
  expect((screen.getByLabelText("Group configuration") as HTMLTextAreaElement).value).toContain("NOT APPLIED");
  expect(screen.getByRole("button", { name: "Download group draft" })).toBeEnabled();
  await userEvent.type(screen.getByLabelText("Description"), "Updated purpose");
  expect(screen.queryByRole("button", { name: "Download group draft" })).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: /activate|save/i })).not.toBeInTheDocument();
});
it("blocks review when the provider registry cannot be verified", async () => {
  vi.mocked(providers.list).mockRejectedValue(new Error("offline"));
  mount();
  await screen.findByText("Could not verify the registry for this draft");
  await userEvent.type(screen.getByLabelText("Group name"), "support");
  expect(screen.getByRole("button", { name: "Review configuration" })).toBeDisabled();
  expect(screen.queryByLabelText("provider / model")).not.toBeInTheDocument();
});
