/**
 * Dashboard slice D1 (16 Oct 2026): a key's model resolution and the tenant default model. Pins:
 *  - M-SOURCE-SHOWN: every row shows the server's effective value and its source chip; nothing is recomputed here.
 *    Mutation: render `stored` instead of `effective`, or drop the chip: red.
 *  - M-FULL-REPLACE: Save sends back every field the read returned, the unedited fallback mode, route preference and
 *    successor flag included. Mutation: drop fallback_mode from the body: red (the PUT would clear it).
 *  - M-SERVER-ADJUDICATES: a refused save shows the server's message and the read is not replaced.
 *  - M-NO-LYING-CONTROL: a viewer gets no edit control; the operator's gateway-wide setting has none for anyone.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import type { KeyResolution } from "@/lib/keys";
import type { OrgDefaultModel } from "@/lib/orgs";

const { mockAuth, keysApi, orgsApi, params } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  keysApi: { resolution: vi.fn(), updatePolicy: vi.fn() },
  orgsApi: { defaultModel: vi.fn(), updateDefaultModel: vi.fn() },
  params: { value: {} as Record<string, string> },
}));
vi.mock("react-router-dom", async (orig) => ({
  ...(await orig<typeof import("react-router-dom")>()),
  useParams: () => params.value,
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/keys", () => ({ keys: keysApi }));
vi.mock("@/lib/orgs", () => ({ orgs: orgsApi }));
vi.mock("@/lib/registry", () => ({ models: { list: vi.fn().mockResolvedValue([
  { model_id: "gpt-5-mini", enabled: true }, { model_id: "claude-haiku-4-5", enabled: true }]) } }));

vi.mock("@/lib/catalog",async orig=>({...await orig<typeof import("@/lib/catalog")>(),catalogPage:async()=>({items:[{id:"gpt-5-mini",object:"model"},{id:"claude-haiku-4-5",object:"model"}],total:2}),catalogEntry:async(id:string)=>({id,object:"model"})}));

import { KeyResolutionSection } from "@/components/hierarchy/KeyResolutionSection";
import ModelDefaults from "@/pages/control/ModelDefaults";
import { ApiError } from "@/lib/api";

const TENANT = { accountId: "t", username: "ta", role: "TENANT_ADMIN", orgId: "org-a", workspaces: [] } as unknown as Me;
const VIEWER = { accountId: "v", username: "vw", role: "VIEWER", orgId: "org-a", workspaces: [] } as unknown as Me;

const READ: KeyResolution = {
  key_id: "k1",
  default_model: { stored: null, effective: "claude-haiku-4-5", source: "tenant", inherited: "claude-haiku-4-5" },
  omitted_model: { stored: "refuse", effective: "refuse", source: "key", inherited: "route" },
  unknown_model: { stored: null, effective: "resolve-only", source: "gateway", inherited: "resolve-only" },
  on_denied: { stored: null, effective: "reject", source: "gateway", inherited: "reject" },
  fallback_mode: "consistency",
  route_preference: "cheapest",
  successor_inherits_allowlist: false,
  tenant_default_model: "claude-haiku-4-5",
};

const REACH: OrgDefaultModel = {
  org_id: "org-a", default_model: "claude-haiku-4-5", known: true, gateway_omitted_model: "route",
  keys_active: 41, keys_inheriting: 27, keys_own_default: 14, keys_refusing: 3,
};

function renderUi(ui: React.ReactElement) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><MemoryRouter>{ui}</MemoryRouter></QueryClientProvider>);
}

beforeEach(() => {
  mockAuth.me = TENANT;
  params.value = {};
  keysApi.resolution.mockResolvedValue(READ);
  keysApi.updatePolicy.mockResolvedValue({});
  orgsApi.defaultModel.mockResolvedValue(REACH);
  orgsApi.updateDefaultModel.mockResolvedValue({});
});
afterEach(() => vi.clearAllMocks());

describe("a key's model resolution", () => {
  it("M-SOURCE-SHOWN: each row shows what requests get and where it comes from", async () => {
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={["gpt-5-mini"]} canEdit />);
    expect(await screen.findByTestId("key-resolution")).toBeInTheDocument();
    expect(screen.getByTestId("source-Default model")).toHaveTextContent("from tenant");
    expect(screen.getByTestId("source-Request with no model")).toHaveTextContent("set on this key");
    expect(screen.getByTestId("source-Unknown model name")).toHaveTextContent("gateway setting");
    expect(screen.getByText("claude-haiku-4-5")).toBeInTheDocument();
    // refuse wins over the default, and the sentence says the default is unused
    expect(screen.getByTestId("resolution-effect")).toHaveTextContent("400 model_required");
    expect(screen.getByTestId("resolution-effect")).toHaveTextContent("not used while this key refuses");
  });

  it("with no default anywhere and routing, the sentence names the rest of the path", async () => {
    keysApi.resolution.mockResolvedValue({ ...READ,
      default_model: { stored: null, effective: null, source: "none", inherited: null },
      omitted_model: { stored: null, effective: "route", source: "gateway", inherited: "route" } });
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={[]} canEdit />);
    expect(await screen.findByTestId("resolution-effect")).toHaveTextContent("cheapest model this key may use");
    expect(screen.getByTestId("source-Default model")).toHaveTextContent("not set");
  });

  it("M-FULL-REPLACE: Save sends every field the read returned, the unedited ones as they were", async () => {
    const user = userEvent.setup();
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={["gpt-5-mini"]} canEdit />);
    await user.click(await screen.findByTestId("edit-resolution"));
    // the inherited values are named on the "use the inherited value" choices
    expect(screen.getByRole("option", { name: "Use the tenant default (claude-haiku-4-5)" })).toBeInTheDocument();
    expect(screen.getByText("Gateway setting (route)")).toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText("Default model"), "gpt-5-mini");
    await user.click(screen.getByText("Route"));
    expect(screen.getByTestId("omitted-help")).toHaveTextContent("Always answered");
    await user.click(screen.getByTestId("save-resolution"));
    await waitFor(() => expect(keysApi.updatePolicy).toHaveBeenCalledTimes(1));
    expect(keysApi.updatePolicy).toHaveBeenCalledWith("k1", {
      default_model: "gpt-5-mini", omitted_model: "route", unknown_model: null, on_denied: null,
      fallback_mode: "consistency", route_preference: "cheapest", successor_inherits_allowlist: false,
    });
  });

  it("choosing the gateway setting stores nothing for that field", async () => {
    const user = userEvent.setup();
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={[]} canEdit />);
    await user.click(await screen.findByTestId("edit-resolution"));
    await user.click(screen.getByText("Gateway setting (route)"));
    await user.click(screen.getByTestId("save-resolution"));
    await waitFor(() => expect(keysApi.updatePolicy).toHaveBeenCalled());
    expect(keysApi.updatePolicy.mock.calls[0][1].omitted_model).toBeNull();
  });

  it("M-SERVER-ADJUDICATES: a refused save shows the server's message and keeps the form", async () => {
    const user = userEvent.setup();
    keysApi.updatePolicy.mockRejectedValue(new ApiError(404, "unknown key k1", "invalid_request_error", null));
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={[]} canEdit />);
    await user.click(await screen.findByTestId("edit-resolution"));
    await user.click(screen.getByTestId("save-resolution"));
    expect(await screen.findByTestId("resolution-error")).toHaveTextContent("Not saved. unknown key k1");
    expect(screen.getByTestId("resolution-editor")).toBeInTheDocument();
  });

  it("M-NO-LYING-CONTROL: without edit rights there is no edit control", async () => {
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={[]} canEdit={false} />);
    expect(await screen.findByTestId("key-resolution")).toBeInTheDocument();
    expect(screen.queryByTestId("edit-resolution")).toBeNull();
    expect(screen.getByText(/Only an admin of this organization/)).toBeInTheDocument();
  });

  it("a stored default outside today's options stays selectable rather than silently dropped", async () => {
    const user = userEvent.setup();
    keysApi.resolution.mockResolvedValue({ ...READ,
      default_model: { stored: "retired-model", effective: "retired-model", source: "key", inherited: null } });
    renderUi(<KeyResolutionSection keyId="k1" modelOptions={["gpt-5-mini"]} canEdit />);
    await user.click(await screen.findByTestId("edit-resolution"));
    expect((screen.getByLabelText("Default model") as HTMLSelectElement).value).toBe("retired-model");
    expect(screen.getByRole("option", { name: "No default" })).toBeInTheDocument();
  });
});

describe("the tenant default model page", () => {
  it("shows the default, its reach over active keys, and the operator's locked setting", async () => {
    renderUi(<ModelDefaults />);
    expect(await screen.findByTestId("default-hint")).toHaveTextContent("currently claude-haiku-4-5");
    expect(orgsApi.defaultModel).toHaveBeenCalledWith("org-a");   // a TENANT_ADMIN's own org
    const reach = screen.getByTestId("default-reach");
    expect(reach).toHaveTextContent("27");
    expect(reach).toHaveTextContent("14");
    expect(reach).toHaveTextContent("3");
    expect(screen.getByText(/41 active keys/)).toBeInTheDocument();
    expect(screen.getByText("operator")).toBeInTheDocument();
    expect(screen.queryByTestId("default-unknown")).toBeNull();
  });

  it("saves the trimmed name, and Clear sends null", async () => {
    const user = userEvent.setup();
    renderUi(<ModelDefaults />);
    const input = await screen.findByLabelText("Tenant default model");
    await user.clear(input);
    await user.type(input, "  gpt-5-mini ");
    await user.click(screen.getByTestId("default-save"));
    await waitFor(() => expect(orgsApi.updateDefaultModel).toHaveBeenCalledWith("org-a", "gpt-5-mini"));
    await user.click(screen.getByTestId("default-clear"));
    await waitFor(() => expect(orgsApi.updateDefaultModel).toHaveBeenLastCalledWith("org-a", null));
  });

  it("an ADMIN opens any org from the roster route", async () => {
    mockAuth.me = { ...TENANT, role: "ADMIN", orgId: null } as unknown as Me;
    params.value = { orgId: "org-b" };
    renderUi(<ModelDefaults />);
    await screen.findByTestId("default-hint");
    expect(orgsApi.defaultModel).toHaveBeenCalledWith("org-b");
  });

  it("an unknown name is explained, not refused", async () => {
    orgsApi.defaultModel.mockResolvedValue({ ...REACH, default_model: "my-group-typo", known: false });
    renderUi(<ModelDefaults />);
    expect(await screen.findByTestId("default-unknown")).toHaveTextContent("not a registered model, alias or routing group");
  });

  it("a refused save shows the server's message and the value still in force", async () => {
    const user = userEvent.setup();
    orgsApi.updateDefaultModel.mockRejectedValue(new ApiError(400, "default_model must be at most 200 characters",
      "invalid_request_error", null));
    renderUi(<ModelDefaults />);
    await user.click(await screen.findByTestId("default-save"));
    expect(await screen.findByTestId("default-error")).toHaveTextContent("still claude-haiku-4-5");
  });

  it("M-NO-LYING-CONTROL: a viewer sees the default and the reach, with no way to change it", async () => {
    mockAuth.me = VIEWER;
    renderUi(<ModelDefaults />);
    expect(await screen.findByLabelText("Tenant default model")).toBeDisabled();
    expect(screen.queryByTestId("default-save")).toBeNull();
    expect(screen.queryByTestId("default-clear")).toBeNull();
  });
});
