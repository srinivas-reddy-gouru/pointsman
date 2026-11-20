import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";

/**
 * The team-guardrails pins - three levels, with the binding level FROM THE SERVER. Named
 * mutations, each proven RED against the built component:
 *  - M-BINDING-FROM-SERVER - the badge renders the server's binding field; a fixture carries a
 *    GROUP ROW whose mode moves nothing (enforce over enforce) and the server says
 *    organization - recompute client-side from the raw rows and the badge flips to team -> red
 *  - M-PAIR-VISIBLE     - a team-bound cap shows the level above's number with the team's
 *    binding ('The organisation allows 50, your 20 applies'); drop the line -> red
 *  - M-INHERITED-SOURCE - an untouched facet shows the inherited value and its source
 *    ('from the gateway'); drop the badge -> red
 *  - M-TIGHTEN-ONLY-SAID - every rule says the team may only tighten, and a rule whose tenant
 *    may relax says the right does not reach the team; drop the copy -> red
 *  - M-UNDECIDED-NOT-OFFERED - a param with no ruled direction gets NO control (the exported
 *    decided-direction gate); offer it -> red
 */

const { wsMock, updateMock } = vi.hoisted(() => ({ wsMock: vi.fn(), updateMock: vi.fn() }));
vi.mock("@/lib/control", async (orig) => {
  const actual = await orig<typeof import("@/lib/control")>();
  return {
    ...actual,
    control: { ...actual.control, workspaceGuardrails: wsMock, updateWorkspaceGuardrail: updateMock },
  };
});

import TeamGuardrails from "@/pages/control/TeamGuardrails";
import type { WorkspaceRuleView } from "@/lib/control";

const facet = (enabled: boolean, mode: "enforce" | "monitor", params: Record<string, unknown> = {}) =>
  ({ enabled, mode, params });

const row = (over: Partial<WorkspaceRuleView>): WorkspaceRuleView => ({
  rule: "max-messages", stage: "input", order: 1, tenant_policy: "tighten_only",
  global: facet(true, "monitor", { max: 100 }),
  tenant: null, group: null,
  effective: facet(true, "monitor", { max: 100 }),
  binding: { enabled: "global", mode: "global", params: { max: "global" } },
  patterns_source: null,
  ...over,
});

function renderTeam() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <TeamGuardrails workspaceId="ws-1" workspaceName="Health" />
    </QueryClientProvider>,
  );
}

beforeEach(() => vi.clearAllMocks());

describe("the binding level comes from the server (M-BINDING-FROM-SERVER)", () => {
  it("a group row whose mode moves nothing does NOT show team as binding", async () => {
    wsMock.mockResolvedValue([row({
      tenant: facet(true, "enforce", { max: 50 }),
      group: facet(true, "enforce", { max: 20 }),   // enforce over enforce: moves nothing
      effective: facet(true, "enforce", { max: 20 }),
      binding: { enabled: "global", mode: "organization", params: { max: "team" } },
    })]);
    renderTeam();
    const badge = await screen.findByTestId("badge-mode-max-messages");
    expect(badge.textContent)
      .toContain("from the organisation");   // the server's answer, though a group row exists
    expect(screen.getByTestId("badge-max-max-messages").textContent).toContain("from this team");
  });
});

describe("the composure pair (M-PAIR-VISIBLE)", () => {
  it("a team-bound cap shows the level above's number and the team's as applying", async () => {
    wsMock.mockResolvedValue([row({
      tenant: facet(true, "monitor", { max: 50 }),
      group: facet(true, "monitor", { max: 20 }),
      effective: facet(true, "monitor", { max: 20 }),
      binding: { enabled: "global", mode: "global", params: { max: "team" } },
    })]);
    renderTeam();
    const pair = await screen.findByTestId("pair-max-max-messages");
    expect(pair.textContent).toContain("The organisation allows 50");
    expect(pair.textContent).toContain("your 20 applies");
  });
});

describe("inherited facets (M-INHERITED-SOURCE)", () => {
  it("an untouched rule shows the inherited value with its source, and no pair line", async () => {
    wsMock.mockResolvedValue([row({})]);
    renderTeam();
    const rule = await screen.findByTestId("team-rule");
    expect(within(rule).getByTestId("badge-enabled-max-messages").textContent)
      .toContain("from the gateway");
    expect(within(rule).getByTestId("badge-max-max-messages").textContent)
      .toContain("from the gateway");
    expect(within(rule).queryByTestId("pair-max-max-messages")).not.toBeInTheDocument();
  });
});

describe("the relax ruling, made plain (M-TIGHTEN-ONLY-SAID)", () => {
  it("every rule says the team may only tighten; a tenant-may-relax rule says the right stops at the organisation", async () => {
    wsMock.mockResolvedValue([
      row({}),
      row({ rule: "blocked-pattern", tenant_policy: "tenant_may_relax",
        global: facet(true, "enforce"), effective: facet(true, "enforce"),
        binding: { enabled: "global", mode: "global", params: {} } }),
    ]);
    renderTeam();
    expect((await screen.findByTestId("tighten-max-messages")).textContent)
      .toBe("This team may only tighten this rule.");
    expect(screen.getByTestId("tighten-blocked-pattern").textContent)
      .toBe("Your organisation may relax this rule; this team may only tighten it.");
  });
});

describe("undecided params (M-UNDECIDED-NOT-OFFERED)", () => {
  it("a param with no ruled direction gets no control; the decided cap does", async () => {
    wsMock.mockResolvedValue([
      row({}),
      row({ rule: "azure-content-safety",
        global: facet(true, "monitor", { "severity-threshold": 4 }),
        effective: facet(true, "monitor", { "severity-threshold": 4 }),
        binding: { enabled: "global", mode: "global", params: { "severity-threshold": "global" } } }),
    ]);
    renderTeam();
    await screen.findByTestId("team-guardrails");
    // the cap rule offers its max control (the decided MIN direction)
    expect(screen.getByLabelText("max cap")).toBeInTheDocument();
    // the undecided severity-threshold offers NOTHING editable
    expect(screen.queryByLabelText("severity-threshold cap")).not.toBeInTheDocument();
    const undecided = screen.getAllByTestId("team-rule")
      .find((el) => el.getAttribute("data-rule") === "azure-content-safety")!;
    expect(within(undecided).queryAllByRole("spinbutton")).toHaveLength(0);
    expect(within(undecided).queryAllByRole("textbox")).toHaveLength(0);
  });
});
