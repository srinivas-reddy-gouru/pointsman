/**
 * Quality routing page (S7; AQ53, AQ54 on the UI side). Pins:
 *  - absent quality is never shown as green: no qualified model reads "quality unknown", a baseline without evidence
 *    reads "baseline unqualified", stale evidence reads "stale", unobserved spend reads "unknown" (never $0);
 *  - off and no-policy states say what is (not) enforced;
 *  - promotion only after a valid server preview AND a reason; the active version is sent as expected_version;
 *  - a refused rollback shows the server's reason; a non-administrator sees nothing actionable.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Me } from "@/lib/api";
import { ApiError } from "@/lib/api";

const { mockAuth, q } = vi.hoisted(() => ({
  mockAuth: { me: null as Me | null },
  q: {
    profilePage:vi.fn(),qualifiedPage:vi.fn(),status: vi.fn(), epochPage: vi.fn(), versionPage: vi.fn(), epochs: vi.fn(), epoch: vi.fn(), versions: vi.fn(), preview: vi.fn(), promote: vi.fn(),
    rollback: vi.fn(), auxiliary: vi.fn(), audit: vi.fn(),
  },
}));
vi.mock("@/auth/AuthContext", () => ({ useAuth: () => ({ status: "authenticated", me: mockAuth.me }) }));
vi.mock("@/lib/quality", async (orig) => ({ ...(await orig<typeof import("@/lib/quality")>()), quality: q }));

import QualityRouting from "@/pages/control/QualityRouting";

const ADMIN: Me = { accountId: "a", username: "admin", role: "ADMIN", orgId: null, workspaces: [] };
const VIEWER: Me = { accountId: "v", username: "viewer", role: "VIEWER", orgId: null, workspaces: [] };

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><MemoryRouter><QualityRouting /></MemoryRouter></QueryClientProvider>);
}

const PROFILE_NO_EVIDENCE = {
  id: "support", group: "qsupport", default_for_group: true, rubric: "fields@3", baseline_chain: ["gpt-4o"],
  baseline_evidence: "baseline_unqualified", orgs: "all", task_source: "group_default", exploration_epsilon: 0,
  qualified: [],
};

beforeEach(() => {
  Object.values(q).forEach(f => f.mockReset());
  mockAuth.me = ADMIN;
  q.profilePage.mockResolvedValue({items:[],total:0});q.qualifiedPage.mockResolvedValue({items:[],total:0});
  q.epochPage.mockResolvedValue({ items: [], total: 0 });
  q.versionPage.mockResolvedValue({ items: [], total: 0 });
  q.auxiliary.mockResolvedValue({ enabled: false, state: "disabled: no auxiliary attempt is admitted and no tenant is ever charged for one" });
  q.audit.mockResolvedValue({ enabled: false, sample_rate: 0, queued: null, dropped_since_process_start: null, jobs_by_status: {} });
});

describe("quality routing page", () => {
  it("says the feature is off and shows nothing enforceable", async () => {
    q.status.mockResolvedValue({ enabled: false, policy_loaded: false, last_problem: "feature_disabled" });
    renderPage();
    expect(await screen.findByText(/Quality-guarded routing is off on this gateway/)).toBeTruthy();
    expect(screen.queryByText(/Task profiles/)).toBeNull();
    expect(q.versionPage).not.toHaveBeenCalled();
  });

  it("says that with no policy every quality group refuses", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: false, last_problem: "no_active_version" });
    renderPage();
    expect(await screen.findByText(/refuse every request \(503 quality_policy_unavailable\)/)).toBeTruthy();
  });

  it("never shows absent evidence as qualified", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [PROFILE_NO_EVIDENCE] });
    renderPage();
    expect(await screen.findByText(/quality unknown/)).toBeTruthy();
    expect(screen.getByText("baseline unqualified")).toBeTruthy();
    expect(screen.queryByText("qualified", { selector: "span" })).toBeNull();
  });

  it("marks stale evidence and shows unobserved spend as unknown, never zero", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [{ ...PROFILE_NO_EVIDENCE,
        qualified: [{ model: "gpt-4o-mini", model_version: "v1", epoch_id: "0123456789", evidence_expires_at: "2026-01-01", state: "stale" }] }] });
    q.auxiliary.mockResolvedValue({ enabled: true, account_id: "ops", calls_used: 2, max_calls: 10, spent_micros: 0,
      reserved_micros: 0, unknown_exposure_micros: undefined, max_spend_micros_including_reserved_and_unknown: 1000000,
      in_flight: 0, billing_owner: "operator" });
    renderPage();
    expect(await screen.findByText("stale")).toBeTruthy();
    expect(await screen.findByText(/unknown \(possibly billed/)).toBeTruthy();
    expect(screen.getByText(/operator, never a tenant/)).toBeTruthy();
  });

  it("promotes only after a valid preview and a reason, naming the active version", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [PROFILE_NO_EVIDENCE] });
    q.preview.mockResolvedValueOnce({ valid: false, errors: ["profile p: epoch e is illustrative"], warnings: [], activeVersion: 3, diff: {} })
      .mockResolvedValueOnce({ valid: true, errors: [], warnings: [], activeVersion: 3,
        diff: { p: { added_qualified: ["gpt-4o-mini"], removed_qualified: [], baseline: "gpt-4o", baseline_changed: false, new_profile: false } } });
    q.promote.mockResolvedValue({ version: 4 });
    const user = userEvent.setup();
    renderPage();
    const box = await screen.findByLabelText("policy draft json");
    await user.click(box);
    await user.paste('{"schema":"pointsman.quality-policy/v1"}');
    await user.click(screen.getByText(/Preview against version 3/));
    expect(await screen.findByText(/epoch e is illustrative/)).toBeTruthy();
    await user.type(screen.getByLabelText("promotion reason"), "evidence epoch 7");
    expect((screen.getByText("Promote as the next version") as HTMLButtonElement).disabled).toBe(true);   // reason, invalid
    await user.clear(screen.getByLabelText("promotion reason"));
    await user.click(screen.getByText(/Preview against version 3/));
    await user.click(await screen.findByText("Review models for p"));
    expect(await screen.findByText("add: gpt-4o-mini")).toBeTruthy();
    expect((screen.getByText("Promote as the next version") as HTMLButtonElement).disabled).toBe(true);   // valid, no reason
    await user.type(screen.getByLabelText("promotion reason"), "evidence epoch 7");
    await user.click(screen.getByText("Promote as the next version"));
    await waitFor(() => expect(q.promote).toHaveBeenCalledWith({ schema: "pointsman.quality-policy/v1" }, 3, "evidence epoch 7"));
  });

  it("shows the server's refusal when a rollback would revive expired evidence", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 5,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [PROFILE_NO_EVIDENCE] });
    q.versionPage.mockResolvedValue({ items: [
      { version: 5, status: "ACTIVE", document_sha256: "x", expires_at: "", created_at: "", created_by: "admin", reason: "now", rollback_of: null },
      { version: 4, status: "SUPERSEDED", document_sha256: "y", expires_at: "", created_at: "", created_by: "admin", reason: "before", rollback_of: null }], total: 2 });
    q.rollback.mockRejectedValue(new ApiError(409, "the evidence of epoch e expired", "invalid_request_error", "rollback_refused"));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByText("Roll back to 4"));
    expect((screen.getByText("Confirm rollback") as HTMLButtonElement).disabled).toBe(true);
    await user.type(screen.getByLabelText("rollback reason"), "restore");
    await user.click(screen.getByText("Confirm rollback"));
    expect(await screen.findByText(/rollback_refused: the evidence of epoch e expired/)).toBeTruthy();
    expect(q.rollback).toHaveBeenCalledWith(4, 5, false, "restore");
  });

  it("offers nothing to a non-administrator", async () => {
    mockAuth.me = VIEWER;
    renderPage();
    expect(await screen.findByRole("alert")).toBeTruthy();
    expect(q.status).not.toHaveBeenCalled();
  });
  it("R7: presents the cascade as a format check, never as correctness, and says semantic checks are not implemented", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [PROFILE_NO_EVIDENCE],
      cascade: { enabled: true, groups: ["qsupport"], verifier: "json-fields:total", check: "format",
        semantic_verification: "not_implemented", evidence: "x" } });
    renderPage();
    expect(await screen.findByText("format check only")).toBeTruthy();
    expect(screen.getByText(/not necessarily the right content/)).toBeTruthy();
    expect(screen.getByText(/Semantic verification .* is not implemented/)).toBeTruthy();
    expect(screen.queryByText(/verified answer/i)).toBeNull();
  });

  it("R2: a fenced operator account is shown as an alert with its reason", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false, profiles: [PROFILE_NO_EVIDENCE] });
    q.auxiliary.mockResolvedValue({ enabled: true, account_id: "ops", calls_used: 3, max_calls: 10, spent_micros: 350,
      reserved_micros: 0, unknown_exposure_micros: 0, max_spend_micros_including_reserved_and_unknown: 1000000,
      max_attempt_micros: 900, bounded_adapters: ["openai"], in_flight: 0, fenced: true,
      fence_reason: "attempt a1 cost 350 above its admitted bound 100",
      billing_owner: "operator" });
    renderPage();
    expect(await screen.findByText(/Fenced: an attempt cost more than its admitted bound/)).toBeTruthy();
    expect(screen.getByText(/above its admitted bound 100/)).toBeTruthy();
    // C5: the contract is stated, and the bound is called an estimate, not a hard limit
    expect(screen.getByText(/plain text chat to openai; anything else is refused before sending/)).toBeTruthy();
    expect(screen.getByText(/an estimate, not a hard limit/)).toBeTruthy();
  });

  it("16 Oct 2026: a profile shows how it chooses and its feedback floor; an epoch shows its latency gate", async () => {
    q.status.mockResolvedValue({ enabled: true, policy_loaded: true, last_problem: null, policy_version: 3,
      policy_expires_at: "2026-12-31T00:00:00Z", policy_expired: false,
      profiles: [{ ...PROFILE_NO_EVIDENCE, selection: "cost", feedback_floor: 0.8 }] });
    q.epochPage.mockResolvedValue({ total: 2, items: [
      { id: "e1", profile_id: "support", status: "ADJUDICATED", spec_sha256: "s", illustrative: false,
        respecified_after_look: false, registered_at: "2026-10-16", adjudicated_at: "2026-10-16", result_status: "OK",
        latency_gate: { quantile: 0.95, ratio_max: 1.25, max_ms: 3000 } },
      { id: "e2", profile_id: "support", status: "REGISTERED", spec_sha256: "s", illustrative: false,
        respecified_after_look: false, registered_at: "2026-10-16", adjudicated_at: null, result_status: null,
        latency_gate: null },
    ] });
    renderPage();
    const sel = await screen.findByTestId("selection-support");
    expect(sel).toHaveTextContent("cost");
    expect(sel).toHaveTextContent("the baseline included");
    expect(sel).toHaveTextContent("Feedback floor 0.80");
    expect(await screen.findByTestId("latency-gate-e1")).toHaveTextContent("p95 <= 1.25x baseline, <= 3000 ms");
    expect(screen.getByTestId("latency-gate-e2")).toHaveTextContent("none");
  });
});

it("reaches old policy pages without losing the chosen rollback target", async () => {
  q.status.mockResolvedValue({ enabled: true, policy_loaded: true, policy_version: 100, profiles: [] });
  q.versionPage.mockImplementation(async (page: number) => ({ items: [{ version: page === 0 ? 99 : 74,
    status: "SUPERSEDED", reason: "old", created_by: "operator" }], total: 100 }));
  q.rollback.mockResolvedValue({ version: 101 });
  renderPage();
  await screen.findByText("Roll back to 99");
  await userEvent.click(screen.getByRole("button", { name: "Next policy versions page" }));
  await userEvent.click(await screen.findByText("Roll back to 74"));
  await userEvent.click(screen.getByRole("button", { name: "Previous policy versions page" }));
  await screen.findByText("Roll back to 99");
  await userEvent.type(screen.getByLabelText("rollback reason"), "restore");
  await userEvent.click(screen.getByText("Confirm rollback"));
  await waitFor(() => expect(q.rollback).toHaveBeenCalledWith(74, 100, false, "restore"));
});

it("blocks promotion for a last-page error even if a malformed preview says valid",async()=>{
  q.status.mockResolvedValue({enabled:true,policy_loaded:true,policy_version:9,profiles:[]});
  q.preview.mockResolvedValue({valid:true,activeVersion:9,warnings:[],diff:{},errors:Array.from({length:60},(_,i)=>`blocking-${i}`)});
  renderPage();
  await userEvent.click(await screen.findByLabelText("policy draft json"));
  await userEvent.paste('{"draft":true}');
  await userEvent.click(screen.getByRole("button",{name:/Preview against version 9/}));
  await screen.findByText("blocking-0");
  expect(screen.queryByText("blocking-59")).not.toBeInTheDocument();
  await userEvent.type(screen.getByLabelText("promotion reason"),"reviewed");
  expect(screen.getByRole("button",{name:"Promote as the next version"})).toBeDisabled();
  await userEvent.click(screen.getByRole("button",{name:"Next promotion errors page"}));
  await userEvent.click(screen.getByRole("button",{name:"Next promotion errors page"}));
  expect(screen.getByText("blocking-59")).toBeInTheDocument();
  expect(q.promote).not.toHaveBeenCalled();
});

it("browses profile and qualified-model pages independently without a full status payload",async()=>{
  q.status.mockResolvedValue({enabled:true,policy_loaded:true,policy_version:9});
  q.profilePage.mockImplementation(async(_page:number,_size:number,search:string)=>({items:search&&!"profile-249".includes(search)?[]:[{...PROFILE_NO_EVIDENCE,id:"profile-249",qualified:[],qualified_total:2000,policy_version:9,selection:"cost",feedback_floor:.8}],total:search&&!"profile-249".includes(search)?0:1}));
  q.qualifiedPage.mockImplementation(async(_id:string,_version:number,page:number,size:number,search:string)=>({items:Array.from({length:2000},(_,i)=>({model:`model-${String(i).padStart(4,"0")}`,model_version:"1",state:"qualified",epoch_id:"epoch",evidence_expires_at:"future"})).filter(m=>m.model.includes(search)).slice(page*size,(page+1)*size),total:search?1:2000}));
  renderPage();await screen.findByText("profile-249");
  await userEvent.type(screen.getByRole("searchbox",{name:"Search qualified models for profile-249"}),"1999");
  expect(await screen.findByText("model-1999")).toBeInTheDocument();
  expect(q.qualifiedPage).toHaveBeenLastCalledWith("profile-249",9,0,25,"1999");
  expect(screen.getByText(/Choosing among qualified models/)).toHaveTextContent("cost");
  await userEvent.type(screen.getByRole("searchbox",{name:"Search quality profiles"}),"absent");
  await screen.findByText("No quality profile matches this search.");
  expect(screen.queryByText(/Every quality group refuses \(no_profile\)/)).not.toBeInTheDocument();
});
