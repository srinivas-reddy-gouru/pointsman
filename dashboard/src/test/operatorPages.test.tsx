import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import AuditLog from "@/pages/admin/AuditLog";
import BudgetTrust from "@/pages/observe/BudgetTrust";
import { operator } from "@/lib/operator";
const { auth } = vi.hoisted(() => ({ auth: { role: "ADMIN" } }));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ me: auth }) }));
vi.mock("@/lib/operator", () => ({ operator: { audit: vi.fn(), trustPage: vi.fn() } }));
function mount(page: React.ReactNode) { return render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } })}><MemoryRouter>{page}</MemoryRouter></QueryClientProvider>); }
beforeEach(() => { vi.resetAllMocks(); auth.role = "ADMIN"; });
describe("operator read surfaces", () => {
  it("does not fetch privileged endpoints for a tenant", () => {
    auth.role = "TENANT_ADMIN"; mount(<><AuditLog /><BudgetTrust /></>);
    expect(operator.audit).not.toHaveBeenCalled(); expect(operator.trustPage).not.toHaveBeenCalled();
    expect(screen.getAllByRole("alert")).toHaveLength(2);
  });
  it("applies audit filters explicitly and resets pagination", async () => {
    vi.mocked(operator.audit).mockResolvedValue(Array.from({ length: 50 }, (_, i) => ({ id: String(i), occurred_at: "2026-09-27T00:00:00Z", actor: "owner", action: "update", target_type: "provider", target_id: "p1", detail: {} })));
    mount(<AuditLog />); await screen.findByText("Page 1 | 50 events");
    await userEvent.click(screen.getByRole("button", { name: "Next" }));
    await waitFor(() => expect(operator.audit).toHaveBeenLastCalledWith({ target: "", since: "", page: 1 }));
    await userEvent.type(screen.getByLabelText("Target ID"), "p1");
    expect(operator.audit).toHaveBeenLastCalledWith({ target: "", since: "", page: 1 });
    await userEvent.click(screen.getByRole("button", { name: "Apply filters" }));
    await waitFor(() => expect(operator.audit).toHaveBeenLastCalledWith({ target: "p1", since: "", page: 0 }));
  });
  it("does not confuse an audit error with an empty history", async () => {
    vi.mocked(operator.audit).mockRejectedValue(new Error("offline")); mount(<AuditLog />);
    expect(await screen.findByText("Could not load audit history")).toBeInTheDocument();
    expect(screen.queryByText(/No audit events/)).not.toBeInTheDocument();
  });
  it("shows raw trust state and never presents an attestation control", async () => {
    vi.mocked(operator.trustPage).mockResolvedValue({ items: [{ tag: "t1", generation: 3, state: "FENCED", activation: "PENDING" }], total:1, inventory_total:1,fenced_total:1,recovering_total:0 });
    mount(<BudgetTrust />); expect(await screen.findByText("t1")).toBeInTheDocument();
    expect(screen.getByRole("cell",{name:"FENCED"})).toBeInTheDocument(); expect(screen.getByText("PENDING")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /attest|reopen|reset/i })).not.toBeInTheDocument();
    expect(screen.getByText(/trusted row alone does not prove/)).toBeInTheDocument();
  });
  it("does not report an unavailable trust inventory as zero fenced tags", async () => {
    vi.mocked(operator.trustPage).mockRejectedValue(new Error("offline")); mount(<BudgetTrust />);
    expect(await screen.findByText("Could not load budget trust")).toBeInTheDocument();
    expect(screen.queryByText("Recorded tags")).not.toBeInTheDocument();
  });
});
