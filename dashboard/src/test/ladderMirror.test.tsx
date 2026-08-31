import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { mirrorLadder, mirrorableModels } from "@/pages/control/ladderMirror";
import type { Model, Provider } from "@/lib/registry";
import { ApiError } from "@/lib/api";

// The panel asks the engine first (Phase 3); THESE tests pin the fallback path - a gateway
// without the explain endpoint (404) gets the registry mirror exactly as it shipped.
const { explainMock } = vi.hoisted(() => ({ explainMock: vi.fn() }));
vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { routingExplain: explainMock },
}));

import LadderWhatIf from "@/pages/control/LadderWhatIf";

/**
 * The ladder mirror - "if this provider dies, who could serve?"
 *
 * <p>Two families of pin. FIDELITY to the ladder's own rung semantics (FallbackLadder's javadoc):
 * rung 1 is the same model elsewhere, 1.5 is the explicit chain followed transitively with a
 * cycle guard, 2 is the family minus what earlier rungs listed. And HONESTY about what a registry
 * mirror cannot know: the tier rungs are absent by design, the caveat names the allow set and
 * live breaker state, and "reaches" is about standing deployments - never a promise of serving.
 */

const model = (provider: string, id: string, over: Partial<Model> = {}): Model =>
  ({ id: `${provider}-${id}`, provider_name: provider, model_id: id, enabled: true,
     fallback_model: null, family: null, ...over } as Model);
const provider = (name: string, enabled = true): Provider =>
  ({ id: `p-${name}`, name, enabled } as Provider);

const MODELS: Model[] = [
  model("openai", "gpt-4o", { family: "gpt-4", fallback_model: "gpt-4o-mini" }),
  model("azure", "gpt-4o", { family: "gpt-4" }),
  model("openai", "gpt-4o-mini", { family: "gpt-4", fallback_model: "claude-haiku-4-5" }),
  model("anthropic", "claude-haiku-4-5", { family: "claude" }),
  model("openai", "gpt-4-turbo", { family: "gpt-4" }),
  model("ollama", "llama-3", { family: "llama", enabled: false }),
];
const PROVIDERS: Provider[] = [provider("openai"), provider("azure"), provider("anthropic"), provider("ollama")];

describe("the rungs, as the ladder defines them", () => {
  it("rung 1 is every deployment of the same model", () => {
    const r = mirrorLadder("gpt-4o", MODELS, PROVIDERS, new Set());
    expect(r.rungs[0].entries.map((e) => e.provider).sort()).toEqual(["azure", "openai"]);
    expect(r.reachesRung).toBe("1");
  });

  it("rung 1.5 follows the declared chain transitively", () => {
    // gpt-4o -> gpt-4o-mini -> claude-haiku-4-5
    const r = mirrorLadder("gpt-4o", MODELS, PROVIDERS, new Set());
    expect(r.rungs[1].label).toBe("1.5");
    expect(r.rungs[1].entries.map((e) => e.model)).toEqual(["gpt-4o-mini", "claude-haiku-4-5"]);
  });

  it("the chain is cycle-guarded - a loop terminates instead of hanging the page", () => {
    const looped = [
      model("a", "m1", { fallback_model: "m2" }),
      model("a", "m2", { fallback_model: "m1" }),
    ];
    const r = mirrorLadder("m1", looped, [provider("a")], new Set());
    expect(r.rungs[1].entries.map((e) => e.model)).toEqual(["m2"]);   // once, not forever
  });

  it("rung 2 is the family minus everything an earlier rung already listed", () => {
    const r = mirrorLadder("gpt-4o", MODELS, PROVIDERS, new Set());
    // gpt-4o (rung 1) and gpt-4o-mini (chain) are excluded; gpt-4-turbo remains
    expect(r.rungs[2].entries.map((e) => e.model)).toEqual(["gpt-4-turbo"]);
  });

  it("downing the primary's provider moves the reach to the next standing rung entry", () => {
    const r = mirrorLadder("gpt-4o", MODELS, PROVIDERS, new Set(["openai"]));
    // azure still deploys gpt-4o - rung 1 still stands
    expect(r.reachesRung).toBe("1");
    const both = mirrorLadder("gpt-4o", MODELS, PROVIDERS, new Set(["openai", "azure"]));
    // rung 1 felled entirely; the chain's first standing link is anthropic's haiku
    expect(both.reachesRung).toBe("1.5");
    expect(both.exhausted).toBe(false);
  });

  it("exhaustion is called out rather than showing an empty green", () => {
    const r = mirrorLadder("gpt-4o", MODELS, PROVIDERS,
      new Set(["openai", "azure", "anthropic"]));
    expect(r.reachesRung).toBeNull();
    expect(r.exhausted).toBe(true);
  });

  it("a disabled row or a disabled provider is listed and struck, never hidden", () => {
    // llama-3's ROW is disabled; and a model on a disabled PROVIDER is equally not standing
    const r = mirrorLadder("llama-3", MODELS, PROVIDERS, new Set());
    expect(r.rungs[0].entries[0].enabled).toBe(false);
    expect(r.exhausted).toBe(true);

    const offProvider = mirrorLadder("gpt-4o",
      MODELS.filter((m) => m.provider_name !== "azure"),
      [provider("openai", false), provider("anthropic")], new Set());
    expect(offProvider.rungs[0].entries[0].enabled).toBe(false);
  });

  it("mirrorableModels dedupes deployments into one askable name", () => {
    expect(mirrorableModels(MODELS)).toContain("gpt-4o");
    expect(mirrorableModels(MODELS).filter((m) => m === "gpt-4o")).toHaveLength(1);
  });
});

describe("the panel, on a gateway without the explain endpoint (the labeled mirror fallback)", () => {
  beforeEach(() => {
    explainMock.mockReset();
    explainMock.mockRejectedValue(new ApiError(404, "Not Found", null, null));
  });

  function renderPanel() {
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    return render(
      <QueryClientProvider client={qc}>
        <LadderWhatIf providers={PROVIDERS} models={MODELS} />
      </QueryClientProvider>,
    );
  }

  it("pulls a plug and re-derives, with the reach chip moving", async () => {
    renderPanel();
    await userEvent.selectOptions(screen.getByTestId("whatif-model"), "gpt-4o");
    expect(within(await screen.findByTestId("whatif-rung-1")).getByText("the ladder reaches here")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("whatif-provider-openai"));
    await userEvent.click(screen.getByTestId("whatif-provider-azure"));
    expect(within(await screen.findByTestId("whatif-rung-1.5")).getByText("the ladder reaches here")).toBeInTheDocument();
    expect(within(screen.getByTestId("whatif-rung-1")).queryByText("the ladder reaches here")).toBeNull();
  });

  it("labels itself the mirror, and the caveat says the endpoint is not served here", async () => {
    renderPanel();
    expect(await screen.findByTestId("whatif-source-mirror")).toBeInTheDocument();
    const caveat = await screen.findByTestId("whatif-honesty");
    expect(caveat.textContent).toContain("does not serve the explain endpoint");
    expect(caveat.textContent).toContain("allow set");
    expect(caveat.textContent).toContain("live breaker state");
    expect(caveat.textContent).toMatch(/tier rungs \(3-5\) are not mirrored/);
    expect(screen.queryByTestId("whatif-source-engine")).toBeNull();
  });

  it("exhaustion under the hypothesis is loud", async () => {
    renderPanel();
    await userEvent.selectOptions(screen.getByTestId("whatif-model"), "gpt-4o");
    for (const p of ["openai", "azure", "anthropic"]) {
      await userEvent.click(screen.getByTestId(`whatif-provider-${p}`));
    }
    expect(await screen.findByTestId("whatif-exhausted")).toBeInTheDocument();
  });
});
