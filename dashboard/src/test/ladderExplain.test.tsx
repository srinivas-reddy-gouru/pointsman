/**
 * Phase 3 FE — the what-if drawer in ENGINE mode: GET /admin/routing/explain answers, and the
 * panel renders the server's ladder. Pins:
 *  · M-EXPLAIN-SOURCE-LABELED: the source chip says the engine answered; the mirror chip and
 *    the mirror's caveat are absent — one source on screen, named.
 *  · M-EXPLAIN-TIER-RUNGS: the tier rungs (3-5) render from the wire — the thing the client
 *    mirror refuses to guess is exactly what the engine adds.
 *  · M-EXPLAIN-SERVER-STANDING: `standing` decides the strike, never a client recomputation —
 *    an entry whose health flags all read fine but whose standing is false still strikes,
 *    because only the server composed that verdict.
 *  · M-EXPLAIN-HYPOTHESIS-TO-SERVER: clicking a provider refires the query with the down list;
 *    the reach chip follows the SERVER's reaches_rung.
 *  · A config-forbidden tier rung renders marked ("switched off in gateway config"), not hidden.
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Model, Provider } from "@/lib/registry";
import type { RoutingExplainResponse, ExplainEntry, ExplainRung } from "@/lib/control";

const { explainMock } = vi.hoisted(() => ({ explainMock: vi.fn() }));
vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { routingExplain: explainMock },
}));

import LadderWhatIf from "@/pages/control/LadderWhatIf";

const model = (provider: string, id: string): Model =>
  ({ id: `${provider}-${id}`, provider_name: provider, model_id: id, enabled: true,
     fallback_model: null, family: null } as Model);
const provider = (name: string): Provider => ({ id: `p-${name}`, name, enabled: true } as Provider);

const MODELS = [model("openai", "gpt-4o"), model("anthropic", "claude-haiku-4-5")];
const PROVIDERS = [provider("openai"), provider("anthropic")];

const entry = (over: Partial<ExplainEntry>): ExplainEntry => ({
  provider: "openai", model: "gpt-4o", deployment: "openai:gpt-4o", breaker: "CLOSED",
  on_cooldown: false, hypothetically_down: false, standing: true, ...over,
});

const rung = (label: string, name: string, entries: ExplainEntry[], allowed = true): ExplainRung =>
  ({ label, name, allowed, entries });

function explainResponse(over: Partial<RoutingExplainResponse> = {}): RoutingExplainResponse {
  return {
    model: "gpt-4o", view: "serviceable", down_hypothesis: [], reaches_rung: "1",
    exhausted: false,
    rungs: [
      rung("1", "the same model, elsewhere", [entry({})]),
      rung("1.5", "the chain you declared", []),
      rung("2", "the same family", []),
      rung("3", "the same tier", [entry({ provider: "anthropic", model: "claude-haiku-4-5",
        deployment: "anthropic:claude-haiku-4-5" })]),
      rung("4", "one tier up", []),
      rung("5", "one tier down", [], false),
    ],
    ...over,
  };
}

function renderPanel() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <LadderWhatIf providers={PROVIDERS} models={MODELS} />
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  explainMock.mockReset();
  explainMock.mockResolvedValue(explainResponse());
});

describe("the what-if drawer in engine mode", () => {
  it("M-EXPLAIN-SOURCE-LABELED + M-EXPLAIN-TIER-RUNGS: the engine's answer renders, tier rungs included", async () => {
    renderPanel();
    expect(await screen.findByTestId("whatif-source-engine")).toBeInTheDocument();
    expect(screen.queryByTestId("whatif-source-mirror")).toBeNull();

    // the tier rung the mirror refuses to guess renders from the wire
    const rung3 = screen.getByTestId("whatif-rung-3");
    expect(within(rung3).getByTestId("whatif-entry-anthropic:claude-haiku-4-5")).toBeInTheDocument();

    // the engine-mode caveat, and never the mirror's
    const caveat = screen.getByTestId("whatif-honesty");
    expect(caveat.textContent).toContain("the same live breaker and cooldown reads");
    expect(caveat.textContent).toContain("serviceable view");
    expect(caveat.textContent).not.toContain("registry mirror");
  });

  it("M-EXPLAIN-SERVER-STANDING: standing decides the strike - healthy-looking flags cannot unstrike it", async () => {
    explainMock.mockResolvedValue(explainResponse({
      reaches_rung: null, exhausted: true,
      rungs: [
        // every health flag reads fine; only the server's composed verdict says not standing.
        // if the client recomputed from the flags this would render unstruck - the pin's point.
        rung("1", "the same model, elsewhere",
          [entry({ standing: false })]),
        rung("1.5", "the chain you declared", []),
        rung("2", "the same family", []),
        rung("3", "the same tier", []),
        rung("4", "one tier up", []),
        rung("5", "one tier down", []),
      ],
    }));
    renderPanel();
    const struck = await screen.findByTestId("whatif-entry-openai:gpt-4o");
    expect(struck.className).toContain("line-through");
    expect(await screen.findByTestId("whatif-exhausted")).toBeInTheDocument();
  });

  it("annotates WHY in the wire's own words - breaker open, cooling down, downed by you", async () => {
    explainMock.mockResolvedValue(explainResponse({
      rungs: [
        rung("1", "the same model, elsewhere", [
          entry({ breaker: "OPEN", standing: false }),
          entry({ model: "gpt-4o-b", deployment: "openai:gpt-4o-b", on_cooldown: true, standing: false }),
          entry({ model: "gpt-4o-c", deployment: "openai:gpt-4o-c", hypothetically_down: true, standing: false }),
        ]),
        rung("1.5", "the chain you declared", []), rung("2", "the same family", []),
        rung("3", "the same tier", []), rung("4", "one tier up", []), rung("5", "one tier down", []),
      ],
      reaches_rung: null, exhausted: true,
    }));
    renderPanel();
    expect(await screen.findByTestId("whatif-entry-openai:gpt-4o")).toHaveTextContent("breaker open");
    expect(screen.getByTestId("whatif-entry-openai:gpt-4o-b")).toHaveTextContent("cooling down");
    expect(screen.getByTestId("whatif-entry-openai:gpt-4o-c")).toHaveTextContent("downed by you");
  });

  it("a config-forbidden tier rung renders marked, never hidden", async () => {
    renderPanel();
    expect(await screen.findByTestId("whatif-rung-5-forbidden"))
      .toHaveTextContent("switched off in gateway config");
    expect(screen.getByTestId("whatif-rung-5")).toBeInTheDocument();
  });

  it("M-EXPLAIN-HYPOTHESIS-TO-SERVER: downing a provider refires the query with the down list, and the reach follows the server", async () => {
    renderPanel();
    await screen.findByTestId("whatif-source-engine");
    expect(explainMock).toHaveBeenCalledWith("claude-haiku-4-5", []);

    explainMock.mockResolvedValue(explainResponse({
      down_hypothesis: ["openai"], reaches_rung: "3",
      rungs: explainResponse().rungs.map((r) => r.label === "1"
        ? { ...r, entries: r.entries.map((e) => ({ ...e, hypothetically_down: true, standing: false })) }
        : r),
    }));
    await userEvent.click(screen.getByTestId("whatif-provider-openai"));

    expect(explainMock).toHaveBeenLastCalledWith("claude-haiku-4-5", ["openai"]);
    const rung3 = await screen.findByTestId("whatif-rung-3");
    expect(await within(rung3).findByText("the ladder reaches here")).toBeInTheDocument();
  });
});
