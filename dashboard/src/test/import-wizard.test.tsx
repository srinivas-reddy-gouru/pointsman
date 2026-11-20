/**
 * C2 — Connect › Import: the wizard renders C1's PROVEN plan shape (the fixture below is the
 * live dry-run JSON from the C1 stop-and-show, verbatim). Pins:
 *  · all four row states render (chips, rail, diff panel, error callout)
 *  · M-APPLY-OPEN: Apply is DISABLED whenever errors > 0
 *  · M-UNCHANGED-OPEN: an all-unchanged plan never enables Apply
 *  · "Nothing has been changed yet" present on every dry-run view
 *  · the no-delete truth line present (the Kong-sync divergence, named)
 *  · the diff panel renders from/to; the error callout carries message AND suggestion
 *  · malformed JSON blocked client-side (no fetch); malformed YAML surfaces the SERVER's
 *    unparseable message on step 1 (the §6 ruling — the server is the sole validator)
 *  · ADMIN-only nav (D1); 400-with-plan-body re-renders as step 2
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import Import from "@/pages/connect/Import";
import { visibleSections } from "@/shell/nav";
import type { Me } from "@/lib/api";

/** C1's live dry-run plan, verbatim (the stop-and-show JSON). */
const LIVE_PLAN = {
  dry_run: true, applied: false, registry_version: 13,
  plan: {
    entries: [
      { kind: "provider", key: "mockai", action: "UNCHANGED", diff: null, message: null, suggestion: null },
      { kind: "model", key: "mockai/mock-chat", action: "UPDATE",
        diff: { output_per1k: { from: 0.0015, to: 0.0009 } }, message: null, suggestion: null },
      { kind: "model", key: "mockai/mock-demo", action: "CREATE", diff: null, message: null, suggestion: null },
      { kind: "model", key: "grok/grok-beta", action: "ERROR", diff: null,
        message: "unknown provider_name 'grok' - must name an existing providers row (register the provider first)",
        suggestion: "add a provider entry to this file, or create the provider first" },
    ],
    creates: 1, updates: 1, unchanged: 1, errors: 1,
  },
};
const CLEAN_PLAN = {
  ...LIVE_PLAN,
  plan: { ...LIVE_PLAN.plan, entries: LIVE_PLAN.plan.entries.filter((e) => e.action !== "ERROR"), errors: 0 },
};
const ALL_UNCHANGED = {
  ...LIVE_PLAN,
  plan: {
    entries: [{ kind: "provider", key: "mockai", action: "UNCHANGED", diff: null, message: null, suggestion: null }],
    creates: 0, updates: 0, unchanged: 1, errors: 0,
  },
};

const fetchMock = vi.fn();
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

function renderWizard() {
  return render(<MemoryRouter><Import /></MemoryRouter>);
}

/** paste YAML-ish content + submit (bypasses the JSON client gate by not starting with '{') */
async function checkWith(content: string) {
  const user = userEvent.setup();
  await user.click(screen.getByLabelText("Config file content"));
  await user.paste(content);
  await user.click(screen.getByRole("button", { name: /check file/i }));
  return user;
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

describe("the Import wizard", () => {
  it("renders all four row states from the LIVE plan fixture", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");

    expect(await screen.findByTestId("plan-row-unchanged")).toHaveTextContent("= unchanged");
    expect(screen.getByTestId("plan-row-create")).toHaveTextContent("create");
    expect(screen.getByTestId("plan-row-update")).toHaveTextContent("update | 1 field");
    expect(screen.getByTestId("plan-row-error")).toHaveTextContent("error");
  });

  it("states its scope up front: registry only, never deletes, all-or-nothing", async () => {
    // Validated against the backend contract rather than against the page's own history:
    // RegistryImportService.ImportDocument is {providers, models} and nothing else, apply() is
    // atomic, and no writer in it deletes. Operators arrive here expecting a general bulk-import
    // door (users, keys), and finding out otherwise by writing a rejected file is a bad way to
    // learn it.
    renderWizard();
    const scope = await screen.findByTestId("import-scope");
    expect(scope).toHaveTextContent(/Covers providers and models/i);
    expect(scope).toHaveTextContent(/Does not cover organizations, apps, users or API keys/i);
    expect(scope).toHaveTextContent(/Never deletes/i);
    expect(scope).toHaveTextContent(/All or nothing/i);
    expect(scope).toHaveTextContent(/credential_ref: env:/);
  });

  it("M-APPLY-OPEN's target: Apply is DISABLED whenever the plan has errors", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");
    const apply = await screen.findByTestId("apply-button");
    expect(apply).toBeDisabled();
    expect(screen.getByText(/1 error/)).toBeInTheDocument();
    expect(screen.getByText(/all-or-nothing/)).toBeInTheDocument();
  });

  it("M-UNCHANGED-OPEN's target: an all-unchanged plan never enables Apply", async () => {
    fetchMock.mockResolvedValueOnce(json(200, ALL_UNCHANGED));
    renderWizard();
    await checkWith("providers: []");
    expect(await screen.findByTestId("apply-button")).toBeDisabled();
    expect(screen.getByText(/everything matches - nothing to apply/i)).toBeInTheDocument();
  });

  it("a clean plan enables Apply and the dock reads the ready line", async () => {
    fetchMock.mockResolvedValueOnce(json(200, CLEAN_PLAN));
    renderWizard();
    await checkWith("providers: []");
    expect(await screen.findByTestId("apply-button")).toBeEnabled();
    expect(screen.getByText(/2 changes ready/)).toBeInTheDocument();
  });

  it("'Nothing has been changed yet' is present on every dry-run view (the pin)", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");
    expect(await screen.findByTestId("nothing-changed-line"))
        .toHaveTextContent("Nothing has been changed yet");
  });

  it("the no-delete truth line is present (the Kong-sync divergence, named)", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");
    expect(await screen.findByTestId("no-delete-line"))
        .toHaveTextContent(/imports create and update - they never delete/i);
  });

  it("the diff panel renders from/to exactly", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");
    const update = await screen.findByTestId("plan-row-update");
    expect(update).toHaveTextContent(/-\s*output_per1k: 0.0015/);
    expect(update).toHaveTextContent(/\+\s*output_per1k: 0.0009/);
  });

  it("the error callout carries the validator message AND the fix suggestion", async () => {
    fetchMock.mockResolvedValueOnce(json(200, LIVE_PLAN));
    renderWizard();
    await checkWith("providers: []");
    const callout = await screen.findByTestId("error-callout");
    expect(callout).toHaveTextContent("unknown provider_name 'grok'");
    expect(callout).toHaveTextContent("-> fix:");
    expect(callout).toHaveTextContent("add a provider entry to this file");
  });

  it("malformed JSON is blocked CLIENT-side - no request leaves the browser", async () => {
    renderWizard();
    await checkWith("{ this is not json");
    expect(await screen.findByTestId("step1-error")).toHaveTextContent(/isn't valid JSON/i);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("malformed YAML surfaces the SERVER's unparseable message on step 1 (the section 6 ruling)", async () => {
    fetchMock.mockResolvedValueOnce(json(400,
      { error: { message: "unparseable import document: mapping values are not allowed here", type: "invalid_request_error" } }));
    renderWizard();
    await checkWith("this: is: not: yaml:");
    expect(await screen.findByTestId("step1-error"))
        .toHaveTextContent(/unparseable import document/);
    // still on step 1 — the textarea is present
    expect(screen.getByLabelText("Config file content")).toBeInTheDocument();
  });

  it("a 400-WITH-plan-body re-renders as step 2 (apply-time honesty), never a dead screen", async () => {
    fetchMock
      .mockResolvedValueOnce(json(200, CLEAN_PLAN))                                   // dry-run ok
      .mockResolvedValueOnce(json(400, { ...LIVE_PLAN, dry_run: false }));            // apply → rejected w/ plan
    renderWizard();
    const user = await checkWith("providers: []");
    await user.click(await screen.findByTestId("apply-button"));
    // the returned plan (with the error row) is on screen at step 2
    expect(await screen.findByTestId("plan-row-error")).toBeInTheDocument();
    expect(screen.getByTestId("apply-button")).toBeDisabled();
  });

  it("apply success renders the payoff: counts + registry version + the two links", async () => {
    fetchMock
      .mockResolvedValueOnce(json(200, CLEAN_PLAN))
      .mockResolvedValueOnce(json(200, { ...CLEAN_PLAN, dry_run: false, applied: true, registry_version: 14 }));
    renderWizard();
    const user = await checkWith("providers: []");
    await user.click(await screen.findByTestId("apply-button"));
    expect(await screen.findByText("Registry updated")).toBeInTheDocument();
    expect(screen.getByTestId("apply-summary"))
        .toHaveTextContent("1 created | 1 updated | registry v14");
    expect(screen.getByRole("link", { name: "Providers" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Models" })).toBeInTheDocument();
  });
});

describe("the nav gate (D1)", () => {
  const base = { accountId: "a", username: "u", workspaces: [] };
  it("ADMIN sees Import under Connect; TENANT_ADMIN and VIEWER never do", () => {
    const admin = visibleSections({ ...base, role: "ADMIN", orgId: null } as unknown as Me);
    const connect = admin.find((s) => s.key === "connect")!;
    expect(connect.pages.map((p) => p.label)).toContain("Import");

    for (const role of ["TENANT_ADMIN", "VIEWER"]) {
      const sections = visibleSections({ ...base, role, orgId: "o1" } as unknown as Me);
      const labels = sections.flatMap((s) => s.pages.map((p) => p.label));
      expect(labels).not.toContain("Import");
    }
  });
});

it("keeps a last-page error blocking apply and navigates directly to it in a 2000-entry plan", async () => {
  const entries=Array.from({length:2000},(_,i)=>({kind:"model",key:`sample-${i}`,action:i===1999?"ERROR":"CREATE",diff:null,message:i===1999?"last reference is unavailable":null,suggestion:null}));
  fetchMock.mockResolvedValueOnce(json(200,{...LIVE_PLAN,plan:{entries,creates:1999,updates:0,unchanged:0,errors:1}}));
  renderWizard();await checkWith("models: []");
  expect(await screen.findByTestId("apply-button")).toBeDisabled();
  expect(screen.queryByText("last reference is unavailable")).not.toBeInTheDocument();
  await userEvent.click(screen.getByRole("button",{name:"Go to blocking errors (1)"}));
  expect(screen.getByText("last reference is unavailable")).toBeInTheDocument();
  expect(screen.getByTestId("apply-button")).toBeDisabled();
  expect(fetchMock).toHaveBeenCalledTimes(1);
});
