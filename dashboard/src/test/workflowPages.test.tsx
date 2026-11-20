import {verifyJevReferences} from "@/lib/jevConfiguration";
vi.mock("@/lib/jevConfiguration", async importOriginal=>({...await importOriginal<typeof import("@/lib/jevConfiguration")>(), verifyJevReferences:vi.fn().mockResolvedValue(["model-a"])}));
import Delivery from "@/pages/control/Delivery";
import JevSetup from "@/pages/control/JevSetup";
import { control } from "@/lib/control";
import { models } from "@/lib/registry";
import { beforeEach, it, expect, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import Accounts from "@/pages/admin/Accounts";
import Memberships from "@/pages/admin/Memberships";
import RecoveryAssistant from "@/pages/observe/RecoveryAssistant";
import { accounts } from "@/lib/accounts";
import { memberships } from "@/lib/memberships";
import { hierarchy } from "@/lib/hierarchy";
import { operator } from "@/lib/operator";
const { me } = vi.hoisted(() => ({
  me: {
    accountId: "self",
    role: "ADMIN",
    orgId: null as string | null,
    workspaces: [],
  },
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ me }) }));
vi.mock("@/lib/accounts", () => ({
  accounts: { list: vi.fn(), page: vi.fn(), update: vi.fn() },
}));
vi.mock("@/lib/memberships", () => ({
  memberships: { list: vi.fn(), page: vi.fn(), add: vi.fn(), remove: vi.fn() },
}));
vi.mock("@/lib/hierarchy", () => ({ hierarchy: { app: vi.fn() } }));
vi.mock("@/lib/operator", () => ({
  operator: { trust: vi.fn(), trustPage: vi.fn(), trustEntry: vi.fn(), attest: vi.fn() },
}));
function mount(page: React.ReactNode, url = "/") {
  return render(
    <QueryClientProvider
      client={
        new QueryClient({
          defaultOptions: { queries: { retry: false, gcTime: 0 } },
        })
      }
    >
      <MemoryRouter initialEntries={[url]}>{page}</MemoryRouter>
    </QueryClientProvider>,
  );
}
const row = {
  tag: "sample",
  generation: 3,
  state: "FENCED",
  activation: "PENDING",
};
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(verifyJevReferences).mockResolvedValue(["model-a"]);
  me.role = "ADMIN";
  vi.mocked(accounts.page).mockResolvedValue({ items: [
    { id: "self", username: "operator", role: "ADMIN", enabled: true },
    { id: "target", username: "target", role: "VIEWER", enabled: true },
  ], total: 2, total_items: 2, page: 0, size: 25 });
  vi.mocked(operator.trustPage).mockResolvedValue({ items:[row],total:1,inventory_total:1,fenced_total:1,recovering_total:0 });
  vi.mocked(operator.trustEntry).mockResolvedValue(row);
  vi.mocked(operator.trust).mockResolvedValue([row]);
});
it("does not fetch privileged account or recovery data for a tenant", () => {
  me.role = "TENANT_ADMIN";
  mount(
    <>
      <Accounts />
      <RecoveryAssistant />
    </>,
  );
  expect(accounts.page).not.toHaveBeenCalled();
  expect(operator.trust).not.toHaveBeenCalled();
});
it("disables self-disable and confirms a target change before sending it", async () => {
  vi.mocked(accounts.update).mockResolvedValue({
    id: "target",
    username: "target",
    role: "VIEWER",
    enabled: false,
  });
  mount(<Accounts />);
  await screen.findByText("operator");
  const buttons = screen.getAllByRole("button", { name: "Disable" });
  expect(buttons[0]).toBeDisabled();
  await userEvent.click(buttons[1]);
  expect(accounts.update).not.toHaveBeenCalled();
  await userEvent.click(screen.getByRole("button", { name: "Confirm update" }));
  await waitFor(() =>
    expect(accounts.update).toHaveBeenCalledWith("target", { enabled: false }),
  );
});
it("keeps an account mutation failure visible and does not retry automatically", async () => {
  vi.mocked(accounts.update).mockRejectedValue(
    new Error("Account changed; refresh"),
  );
  mount(<Accounts />);
  await screen.findByText("operator");
  await userEvent.click(screen.getAllByRole("button", { name: "Disable" })[1]);
  await userEvent.click(screen.getByRole("button", { name: "Confirm update" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("Account changed");
  expect(accounts.update).toHaveBeenCalledTimes(1);
});
it("requires matched password confirmation and discards it on cancel", async () => {
  mount(<Accounts />);
  await screen.findByText("operator");
  await userEvent.click(
    screen.getAllByRole("button", { name: "Change password" })[1],
  );
  await userEvent.type(
    screen.getByLabelText("New password"),
    "long-enough-password",
  );
  expect(screen.getByRole("button", { name: "Confirm update" })).toBeDisabled();
  await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
  await userEvent.click(
    screen.getAllByRole("button", { name: "Change password" })[1],
  );
  expect(screen.getByLabelText("New password")).toHaveValue("");
  expect(accounts.update).not.toHaveBeenCalled();
});
async function reviewRecovery() {
  mount(<RecoveryAssistant />);
  await screen.findByRole("option", { name: /sample/ });
  await userEvent.selectOptions(
    screen.getByLabelText("Fenced budget tag"),
    "sample",
  );
  await userEvent.type(
    screen.getByLabelText("Durable evidence reference"),
    "incident-1",
  );
  await userEvent.click(
    screen.getByLabelText("Reviewed counter balances (JSON, integer micros)"),
  );
  await userEvent.paste('{"{sample}:limitrule:r1:202609":123}');
  await userEvent.click(
    screen.getByRole("button", { name: "Review attestation" }),
  );
}
it("requires reviewed evidence and typed tag; refuses generation drift without submitting", async () => {
  await reviewRecovery();
  expect(
    screen.getByRole("button", { name: "Attest reviewed balances" }),
  ).toBeDisabled();
  await userEvent.click(screen.getByRole("checkbox"));
  await userEvent.type(
    screen.getByLabelText("Type the exact tag to confirm"),
    "sample",
  );
  vi.mocked(operator.trustEntry).mockResolvedValue({ ...row, generation: 4 });
  await userEvent.click(
    screen.getByRole("button", { name: "Attest reviewed balances" }),
  );
  expect(await screen.findByRole("alert")).toHaveTextContent(
    "Trust state changed",
  );
  expect(operator.attest).not.toHaveBeenCalled();
  expect(
    screen.queryByRole("button", { name: "Attest reviewed balances" }),
  ).not.toBeInTheDocument();
});
it("submits an attestation exactly once and preserves the reviewed generation", async () => {
  vi.mocked(operator.attest).mockResolvedValue({
    tag: "sample",
    generation: 4,
  });
  await reviewRecovery();
  await userEvent.click(screen.getByRole("checkbox"));
  await userEvent.type(
    screen.getByLabelText("Type the exact tag to confirm"),
    "sample",
  );
  await userEvent.click(
    screen.getByRole("button", { name: "Attest reviewed balances" }),
  );
  await screen.findByText(/Attestation accepted/);
  expect(operator.attest).toHaveBeenCalledTimes(1);
  expect(operator.attest).toHaveBeenCalledWith("sample", {
    expected_generation: 3,
    evidence_ref: "incident-1",
    balances: { "{sample}:limitrule:r1:202609": 123 },
  });
});
it("does not allow a workspace MEMBER to manage memberships", async () => {
  me.role = "VIEWER";
  vi.mocked(hierarchy.app).mockResolvedValue({
    id: "app-1",
    org_id: "org-1",
    name: "Workspace",
  } as Awaited<ReturnType<typeof hierarchy.app>>);
  vi.mocked(memberships.page).mockResolvedValue({ total: 1, total_items: 1, items: [
    {
      id: "member",
      workspace_id: "app-1",
      account_id: "target",
      workspace_role: "MEMBER",
      created_at: "2026-09-27T00:00:00Z",
    },
  ] });
  mount(<Memberships />, "/admin-area/members?app=app-1");
  await screen.findByText("target");
  expect(screen.getByRole("button", { name: "Remove" })).toBeDisabled();
  expect(
    screen.queryByRole("button", { name: "Review membership" }),
  ).not.toBeInTheDocument();
});

vi.mock("@/lib/control", () => ({ control: { effective: vi.fn() } }));
vi.mock("@/lib/registry", () => ({ models: { list: vi.fn(), page: vi.fn(), availableIds: vi.fn() } }));
it("does not fetch configuration or registry data for tenant-only setup access", () => {
  me.role = "TENANT_ADMIN";
  mount(
    <>
      <Delivery />
      <JevSetup />
    </>,
  );
  expect(control.effective).not.toHaveBeenCalled();
  expect(models.list).not.toHaveBeenCalled();
});
it("reviews file-managed configuration and compares fresh observed values", async () => {
  vi.mocked(control.effective).mockResolvedValue({
    routing: [],
    budgets: [],
    guardrails: [],
    cache: [
      {
        key: "pointsman.cache.enabled",
        value: true,
        source: "yaml",
        mutability: "boot",
        description: "",
      },
    ],
  });
  mount(<Delivery />);
  await screen.findByRole("option", { name: "Answer reuse" });
  await userEvent.type(screen.getByLabelText("Change name"), "Disable reuse");
  await userEvent.selectOptions(
    screen.getByLabelText("Setting"),
    "pointsman.cache.enabled",
  );
  await userEvent.selectOptions(
    screen.getByLabelText("Desired value"),
    "false",
  );
  await userEvent.click(
    screen.getByRole("button", { name: "Review delivery package" }),
  );
  await userEvent.click(
    screen.getByRole("button", { name: "Fetch and compare" }),
  );
  expect(await screen.findByText(/Configuration differs/)).toBeInTheDocument();
  await userEvent.selectOptions(
    screen.getByLabelText("Compare against"),
    "before",
  );
  expect(screen.queryByText(/Configuration differs/)).not.toBeInTheDocument();
  await userEvent.click(
    screen.getByRole("button", { name: "Fetch and compare" }),
  );
  expect(await screen.findByText(/All reviewed values match/)).toBeInTheDocument();
});
it("uses ordered model selection for Jev and invalidates an edited review", async () => {
  vi.mocked(control.effective).mockResolvedValue({
    routing: [],
    cache: [],
    budgets: [],
    guardrails: [],
  });
  vi.mocked(models.page).mockResolvedValue({ items: [
    { id: "1", model_id: "model-a", provider_name: "provider-a", enabled: true },
  ] as Awaited<ReturnType<typeof models.list>>, total: 1, page: 0, size: 25, modelCounts: {} });
  vi.mocked(models.availableIds).mockImplementation(async ids => ids.filter(id => id === "model-a"));
  mount(<JevSetup />);
  await screen.findByRole("button", { name: "Add model-a to code" });
  await userEvent.type(
    screen.getByLabelText("Allowed tenant identifiers"),
    "tenant-a",
  );
  await userEvent.click(screen.getByRole("button", { name: "Add model-a to code" }));
  await userEvent.click(screen.getByRole("checkbox", {name:/I have reviewed classifier data transfer/}));
  await userEvent.click(
    screen.getByRole("button", { name: "Review Jev configuration" }),
  );
  expect(
    ((await screen.findByLabelText("Jev YAML")) as HTMLTextAreaElement).value,
  ).toContain("JEV_API_KEY");
  await userEvent.click(
    screen.getByRole("button", { name: "Remove model-a from code" }),
  );
  expect(screen.queryByLabelText("Jev YAML")).not.toBeInTheDocument();
});

it("browses accounts beyond page one and searches on the server", async () => {
  vi.mocked(accounts.page).mockImplementation(async (page, size, search) => ({
    items: [{ id: "target", username: search ? "needle" : `page-${page}`, role: "VIEWER", enabled: true }],
    total: search ? 1 : 60, total_items: search ? 1 : 60, page, size,
  }));
  mount(<Accounts />);
  await screen.findByText("page-0");
  await userEvent.click(screen.getByRole("button", { name: "Next accounts page" }));
  await screen.findByText("page-1");
  expect(accounts.page).toHaveBeenLastCalledWith(1, 25, "");
  await userEvent.type(screen.getByRole("searchbox", { name: "Search accounts" }), "needle");
  await screen.findByText("needle");
  expect(accounts.page).toHaveBeenLastCalledWith(0, 25, "needle");
  expect(screen.getByRole("button", { name: "Next accounts page" })).toBeDisabled();
});
