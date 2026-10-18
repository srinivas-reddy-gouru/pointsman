import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Link, Route, Routes } from "react-router-dom";
import { SetupJourneyProvider, SetupJourneyStrip } from "@/components/workspace/SetupJourney";
import { useSetupJourney, journeyStorageKey } from "@/lib/setupJourney";
import { RecordedRequestCheck, RequestCorrelation } from "@/components/workspace/RecordedRequestCheck";
import GetStarted from "@/pages/connect/GetStarted";
import { ApiError, type Me } from "@/lib/api";

const state = vi.hoisted(() => ({me: {accountId:"sample-admin", username:"sample",role:"ADMIN",orgId:null,workspaces:[]} as Me, summary: vi.fn(), request: vi.fn()}));
vi.mock("@/auth/AuthContext", () => ({useAuth: () => ({me: state.me})}));
vi.mock("@/lib/registry", () => ({registrySummary: state.summary}));
vi.mock("@/lib/observe", () => ({observe: {request: state.request}}));
const UUID = "00000000-0000-4000-8000-000000000001";
const receipt = {requestId:"req-sample", gatewayRequestId:UUID, traceId:null, status:200, receivedAt:"2026-10-17T12:00:00Z"};
const record = {id:42, request_id:UUID, status:200, model:"sample-model",provider:"sample-provider", total_tokens:null,cost_usd:null, created_at:"2026-10-17T12:00:01Z"};
function Remember() { const guide = useSetupJourney(); return <><button onClick={() => guide?.remember(receipt)}>Remember sample response</button><RequestCorrelation /><RecordedRequestCheck account={state.me.accountId} /></>; }
function Host({account=state.me.accountId}: {account?:string}) {
  return <SetupJourneyProvider key={account} account={account}><SetupJourneyStrip me={state.me} /><Routes><Route path="/" element={<GetStarted/>}/><Route path="/observe/requests" element={<Remember/>}/></Routes><Link to="/">Return to recipes</Link><Link to="/observe/requests">Requests route</Link></SetupJourneyProvider>;
}
function wrapper(children:React.ReactNode) {return <MemoryRouter><QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:false}}})}>{children}</QueryClientProvider></MemoryRouter>;}
beforeEach(() => {
  localStorage.clear(); state.me = {accountId:"sample-admin",username:"sample",role:"ADMIN",orgId:null,workspaces:[]};
  state.summary.mockReset().mockResolvedValue({enabledProviders:2,enabledModels:25});
  state.request.mockReset().mockResolvedValue(record);
});
describe("existing onboarding journey", () => {
  it("uses current configuration counts without turning navigation into saved or verified progress", async () => {
    render(wrapper(<Host/>));
    expect(await screen.findByText(/2 enabled providers and 25 enabled models/)).toBeVisible();
    await userEvent.click(screen.getByRole("link", {name:"Review providers"}));
    expect(state.request).not.toHaveBeenCalled();
    expect(localStorage.getItem(journeyStorageKey(state.me.accountId, location.origin))).toBe('{"recipe":"request","dismissed":false}');
    expect(screen.queryByText(/Behavior verified|Successful ledger outcome/)).not.toBeInTheDocument();
  });
  it.each(["TENANT_ADMIN","VIEWER"] as const)("gives %s appropriate actions instead of forbidden registry writes", async role => {
    state.me = {...state.me,role,orgId:"sample-org"}; render(wrapper(<Host/>));
    expect(screen.getByText(/Your role does not permit registry changes/)).toBeVisible();
    expect(screen.queryByRole("link", {name:"Review providers"})).not.toBeInTheDocument();
    expect(state.summary).not.toHaveBeenCalled();
    if (role === "VIEWER") { expect(screen.queryByRole("link", {name:"Review application keys"})).not.toBeInTheDocument(); expect(screen.getByText(/read-only account cannot issue keys/)).toBeVisible(); }
    else expect(screen.getByRole("link",{name:"Review application keys"})).toBeVisible();
  });
  it("honors the existing workspace member key permission", () => {
    state.me = {...state.me,role:"VIEWER",workspaces:[{workspaceId:"sample-workspace",role:"MEMBER"}]};
    render(wrapper(<Host/>)); expect(screen.getByRole("link",{name:"Review application keys"})).toBeVisible();
  });
  it.each(["empty","error","loading"])("distinguishes %s inventory from completion", async kind => {
    if(kind === "empty") state.summary.mockResolvedValue({enabledProviders:0,enabledModels:0});
    if(kind === "error") state.summary.mockRejectedValue(new Error("offline"));
    if(kind === "loading") state.summary.mockReturnValue(new Promise(() => {}));
    render(wrapper(<Host/>));
    expect(await screen.findByText(kind === "empty" ? /0 enabled providers.*Configuration is incomplete/ : kind === "error" ? /Inventory unavailable.*not evidence of an empty/ : /Reading inventory/)).toBeVisible();
    expect(state.request).not.toHaveBeenCalled();
  });
  it("retains only recipe and dismissal across navigation/reload; revalidates facts and isolates accounts", async () => {
    const view = render(wrapper(<Host/>));
    await userEvent.click(screen.getByRole("button",{name:"Protect a shared budget"}));
    expect(screen.getByRole("region",{name:"Shared budget recipe"})).toHaveTextContent(/\$40.*\$5.*\$6/);
    await userEvent.click(screen.getByRole("link",{name:"Requests route"}));
    await userEvent.click(screen.getByRole("button",{name:"Remember sample response"}));
    await userEvent.click(screen.getByRole("button",{name:"Hide guide"}));
    await userEvent.click(screen.getByRole("link",{name:"Return to recipes"}));
    expect(screen.getByRole("button",{name:"Protect a shared budget"})).toHaveAttribute("aria-pressed","true");
    const saved = localStorage.getItem(journeyStorageKey(state.me.accountId,location.origin))!;
    expect(JSON.parse(saved)).toEqual({recipe:"budget",dismissed:true});
    expect(saved).not.toContain("req-sample"); expect(saved).not.toContain(UUID);
    view.unmount();
    const next = render(wrapper(<Host/>));
    expect(screen.getByRole("button",{name:"Show setup guide"})).toBeVisible();
    expect(screen.queryByRole("region",{name:"Request correlation"})).not.toBeInTheDocument();
    next.rerender(wrapper(<Host account="another-account"/>));
    expect(screen.getByRole("complementary",{name:"Setup journey"})).toBeVisible();
    expect(screen.getByRole("button",{name:"First application request"})).toHaveAttribute("aria-pressed","true");
  });
  it("explains adaptive choices and optional classification without requesting traffic", async () => {
    render(wrapper(<Host/>)); await userEvent.click(screen.getByRole("button",{name:"Consider adaptive routing"}));
    expect(screen.getByRole("region",{name:"Adaptive routing recipe"})).toHaveTextContent(/weighted-random.*balanced and cost/);
    expect(screen.getByText(/Jev is optional task classification/)).toBeVisible();
    expect(state.request).not.toHaveBeenCalled();
  });
});
describe("manual correlation and exact ledger lookup", () => {
  async function open() {render(wrapper(<Host/>)); await userEvent.click(screen.getByRole("link",{name:"Requests route"})); await userEvent.click(screen.getByRole("button",{name:"Remember sample response"}));}
  async function verify() {await userEvent.type(screen.getByLabelText("Ledger request ID"),"42"); await userEvent.click(screen.getByRole("button",{name:"Verify request"}));}
  it("does not convert correlation to an ID or select a latest record; 2xx is only recorded status", async () => {
    await open(); expect(state.request).not.toHaveBeenCalled(); await verify();
    expect(await screen.findByText(/Gateway UUID matches this ledger record/)).toBeVisible();
    expect(state.request).toHaveBeenCalledExactlyOnceWith(42);
    expect(screen.getByText(/Recorded HTTP 200; this proves only/)).toBeVisible();
    expect(screen.getByText(/Tokens: unknown.*Recorded cost: unknown/)).toBeVisible();
    expect(screen.getByRole("link",{name:"Investigate this record"})).toHaveAttribute("href","/observe/investigate?id=42");
  });
  it("refuses a correlation mismatch even when the chosen row has a 2xx status", async () => {
    state.request.mockResolvedValue({...record,request_id:"different-uuid"}); await open(); await verify();
    expect(await screen.findByText(/Correlation mismatch: this is a different request/)).toBeVisible();
    expect(screen.queryByText(/Gateway UUID matches/)).not.toBeInTheDocument();
  });
  it.each([404,503])("keeps HTTP %s pending/unavailable; retry is explicit and exact", async code => {
    state.request.mockRejectedValueOnce(new ApiError(code,"unavailable",null,null)); await open(); await verify();
    expect(await screen.findByRole("alert")).toHaveTextContent(code === 404 ? /Record not yet available/ : /No accounting success established/);
    expect(state.request).toHaveBeenCalledTimes(1);
    await userEvent.click(screen.getByRole("button",{name:"Retry exact record"}));
    await screen.findByText(/Gateway UUID matches/); expect(state.request).toHaveBeenCalledTimes(2);
  });
  it("shows loading separately and clears request-specific state when the account changes", async () => {
    state.request.mockReturnValue(new Promise(() => {}));
    const view = render(wrapper(<Host/>)); await userEvent.click(screen.getByRole("link",{name:"Requests route"})); await userEvent.click(screen.getByRole("button",{name:"Remember sample response"})); await verify();
    expect(await screen.findByText(/Reading that exact record/)).toBeVisible();
    view.rerender(wrapper(<Host account="different-account"/>));
    expect(screen.queryByRole("region",{name:"Request correlation"})).not.toBeInTheDocument();
    expect(screen.getByLabelText("Ledger request ID")).toHaveValue("");
    await waitFor(() => expect(state.request).toHaveBeenCalledTimes(1));
    expect(within(screen.getByRole("region",{name:"Verify ledger record"})).queryByText(/Reading that exact/)).not.toBeInTheDocument();
  });
});
