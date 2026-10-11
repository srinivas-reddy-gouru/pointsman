import { beforeEach, it, expect, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { DispatchHistory } from "@/components/observe/DispatchHistory";
import { observe, type DispatchPage } from "@/lib/observe";
vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({ me: { accountId: "viewer" } }),
}));
vi.mock("@/lib/observe", () => ({ observe: { dispatches: vi.fn() } }));
const data: DispatchPage = {
  request_id: "internal-1",
  correlation_available: true,
  recording_enabled: true,
  page: 0,
  has_next: true,
  items: [
    {
      dispatch_id: "d1",
      sequence: 1,
      rung: 0,
      attempt: 1,
      provider: "provider",
      model: "model-a",
      outcome: "UNKNOWN",
      http_status: null,
      error_class: null,
      cost_usd: null,
      usage_provenance: "UNKNOWN",
      dispatched_at: "2026-09-27T00:00:00Z",
      finished_at: null,
    },
  ],
};
function mount() {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({
          defaultOptions: { queries: { retry: false, gcTime: 0 } },
        })
      }
    >
      <DispatchHistory id={17} />
    </QueryClientProvider>,
  );
}
beforeEach(() => vi.resetAllMocks());
it("uses the exact ledger identity, keeps unknown cost unknown and paginates", async () => {
  vi.mocked(observe.dispatches).mockResolvedValue(data);
  mount();
  await screen.findByText("model-a");
  expect(screen.getByText("Unrecorded", { exact: true })).toBeInTheDocument();
  expect(screen.queryByText("$0.000000")).not.toBeInTheDocument();
  expect(observe.dispatches).toHaveBeenCalledWith(17, 0);
  await userEvent.click(screen.getByRole("button", { name: "Next attempts" }));
  await waitFor(() =>
    expect(observe.dispatches).toHaveBeenLastCalledWith(17, 1),
  );
});
it("does not fabricate attempt absence when correlation is unavailable", async () => {
  vi.mocked(observe.dispatches).mockResolvedValue({
    ...data,
    request_id: null,
    correlation_available: false,
    items: [],
    has_next: false,
  });
  mount();
  expect(await screen.findByText(/Provider attempts cannot be correlated/)).toBeInTheDocument();
  expect(
    screen.queryByText("No dispatch rows returned on this page."),
  ).not.toBeInTheDocument();
});
it("shows unavailable instead of a zero-attempt result on a refused read", async () => {
  vi.mocked(observe.dispatches).mockRejectedValue(new Error("not found"));
  mount();
  await screen.findByText("Provider attempt evidence is unavailable");
  expect(screen.queryByRole("table")).not.toBeInTheDocument();
});
it("says per-attempt recording is not enabled instead of showing an empty attempt list", async () => {
  vi.mocked(observe.dispatches).mockResolvedValue({
    ...data,
    recording_enabled: false,
    items: [],
    has_next: false,
  });
  mount();
  expect(await screen.findByTestId("attempt-recording-off")).toHaveTextContent(
    /Per-attempt recording is not enabled.*docker-compose\.v1\.yml/,
  );
  expect(screen.queryByRole("table")).not.toBeInTheDocument();
  expect(
    screen.queryByText("No dispatch rows returned on this page."),
  ).not.toBeInTheDocument();
});
it("with recording on, an empty page keeps the no-rows wording and no not-enabled notice", async () => {
  vi.mocked(observe.dispatches).mockResolvedValue({
    ...data,
    items: [],
    has_next: false,
  });
  mount();
  expect(
    await screen.findByText("No dispatch rows returned on this page."),
  ).toBeInTheDocument();
  expect(screen.queryByTestId("attempt-recording-off")).not.toBeInTheDocument();
});
