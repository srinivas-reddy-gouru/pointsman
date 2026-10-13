/**
 * N-2b — the successor-narrowing annotation, bound to N-2a's `warnings` wire. Pins:
 *  · the FORMATTER parses every wire shape the single derivation emits, and FALLS BACK VERBATIM on
 *    anything unknown — a new server-side warning shape renders raw, never disappears.
 *  · M-NARROWING-SILENCE: a retired model whose successor fully covers renders the bare → edge and
 *    NO chip — silence is the signal (the no-cry-wolf half). Mutation: render the chip regardless →
 *    red.
 *  · the Models-row chip names the losses, caps at 3 with "+N more", and expands to the panel
 *    ("Callers routed to X lose …" + the standing-property note).
 *  · the import plan carries the entry chip (full list, uncapped) AND the Apply-gate line
 *    ("N entries narrow capability — review before applying"); the gate is ABSENT when nothing
 *    narrows. Mutation: drop the gate → red.
 */
import { formatNarrowing } from "@/lib/narrowing";
import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { NarrowingChip } from "@/components/registry/NarrowingChip";
import type { Model } from "@/lib/registry";

// ── the formatter (pure) ───────────────────────────────────────────────────────────

describe("formatNarrowing - the wire shapes, and the verbatim fallback", () => {
  it("parses all six wire shapes with the right kind", () => {
    expect(formatNarrowing("successor lacks input modality 'image'"))
        .toEqual({ text: "image (input)", kind: "modality" });
    expect(formatNarrowing("successor lacks output modality 'audio'"))
        .toEqual({ text: "audio (output)", kind: "modality" });
    expect(formatNarrowing("successor lacks feature 'tools'"))
        .toEqual({ text: "tools", kind: "feature" });
    expect(formatNarrowing("streaming lost (successor declares no_streaming)"))
        .toEqual({ text: "streaming", kind: "feature" });
    expect(formatNarrowing("max_input narrowed: 128000 -> 32000"))
        .toEqual({ text: "max input narrowed: 128000 -> 32000", kind: "window" });
    expect(formatNarrowing("max_output guarantee dropped (was 8192)"))
        .toEqual({ text: "max output guarantee dropped (was 8192)", kind: "window" });
  });

  it("feature underscores humanize (service_tiers -> 'service tiers')", () => {
    expect(formatNarrowing("successor lacks feature 'service_tiers'").text).toBe("service tiers");
  });

  it("an UNKNOWN shape falls back verbatim - information is never dropped", () => {
    expect(formatNarrowing("some future warning the client has never seen"))
        .toEqual({ text: "some future warning the client has never seen", kind: "other" });
  });
});

// ── the chip (unit) ────────────────────────────────────────────────────────────────

describe("NarrowingChip", () => {
  it("M-NARROWING-SILENCE: empty warnings render NOTHING", () => {
    const { container } = render(<NarrowingChip warnings={[]} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("caps at 3 inline with '+N more'", () => {
    render(<NarrowingChip warnings={[
      "successor lacks input modality 'image'", "successor lacks feature 'tools'",
      "successor lacks feature 'json_mode'", "successor lacks feature 'service_tiers'",
      "max_input narrowed: 100 -> 50",
    ]} />);
    expect(screen.getByText(/successor narrows: image \(input\), tools, json mode/)).toBeInTheDocument();
    expect(screen.getByText("+2 more")).toBeInTheDocument();
  });

  it("uncapped (the plan use) lists everything inline", () => {
    render(<NarrowingChip capped={false} warnings={[
      "successor lacks input modality 'image'", "successor lacks feature 'tools'",
      "successor lacks feature 'json_mode'", "successor lacks feature 'service_tiers'",
    ]} />);
    expect(screen.getByText(/image \(input\), tools, json mode, service tiers/)).toBeInTheDocument();
    expect(screen.queryByText(/more/)).toBeNull();
  });
});

// ── the Models rows ────────────────────────────────────────────────────────────────

const { listMock, providersMock } = vi.hoisted(() => ({
  listMock: vi.fn(),
  providersMock: vi.fn(),
}));
vi.mock("@/lib/registry", async (orig) => {
  const real = await orig<typeof import("@/lib/registry")>();
  return { ...real, models: { ...real.models, list: listMock, page: async () => { const items = await listMock(); return { items, total: items.length, page: 0, size: 25, modelCounts: {} }; } }, providers: { ...real.providers, list: providersMock, page: async () => { const items = await providersMock(); return { items, total: items.length, page: 0, size: 25, modelCounts: {} }; } } };
});

import ModelsPage from "@/pages/connect/Models";

function model(over: Partial<Model>): Model {
  return {
    id: crypto.randomUUID(), provider_name: "mockai", model_id: "m-x", aliases: null,
    input_per1k: 0.001, output_per1k: 0.002, context_window: null, max_output: null,
    cache_read_per1k: null, cache_write_per1k: null,
    capabilities: null, fallback_model: null, enabled: true,
    deprecated_at: null, tags: null, lifecycle: "ACTIVE" as Model["lifecycle"],
    retirement_date: null, successor_model: null, family: null,
    created_at: "2026-07-01T00:00:00Z", updated_at: "2026-07-01T00:00:00Z", ...over,
  };
}

function renderModels() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><ModelsPage /></MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("Models rows - the read-surface annotation", () => {
  beforeEach(() => {
    listMock.mockReset();
    providersMock.mockReset();
    providersMock.mockResolvedValue([{ id: "p1", name: "mockai", adapter_type: "openai_compatible",
      base_url: "http://x", credential_ref: "env:X", enabled: true, created_at: "", updated_at: "" }]);
  });

  it("a narrowing edge shows the arrow + chip, and expands to the loss panel", async () => {
    listMock.mockResolvedValue([model({
      model_id: "m-omni-1", lifecycle: "RETIRED" as Model["lifecycle"], successor_model: "m-text-2",
      warnings: ["successor lacks input modality 'image'", "successor lacks feature 'tools'"],
    })]);
    renderModels();
    expect(await screen.findByText("m-text-2")).toBeInTheDocument();          // the → edge
    const chip = screen.getByRole("button", { name: /successor narrows: image \(input\), tools/ });
    await userEvent.click(chip);
    expect(screen.getByText(/Callers routed to/)).toBeInTheDocument();        // the panel
    expect(screen.getByText(/standing property of the registry, not a rejection/)).toBeInTheDocument();
    expect(screen.getAllByText(/modality|feature/).length).toBeGreaterThan(0); // kind tags
  });

  it("M-NARROWING-SILENCE: a fully-covering successor shows the bare edge and NO chip", async () => {
    listMock.mockResolvedValue([model({
      model_id: "m-vision-2", lifecycle: "RETIRED" as Model["lifecycle"], successor_model: "m-vision-3",
      warnings: [],   // the wire omits/empties when nothing narrowed
    })]);
    renderModels();
    expect(await screen.findByText("m-vision-3")).toBeInTheDocument();        // the edge still shows
    expect(screen.queryByText(/successor narrows/)).toBeNull();               // silence IS the signal
  });

  it("an active model with no successor shows neither edge nor chip", async () => {
    listMock.mockResolvedValue([model({ model_id: "claude-sonnet-4-6" })]);
    renderModels();
    expect(await screen.findByText("claude-sonnet-4-6")).toBeInTheDocument();
    expect(screen.queryByText(/successor narrows/)).toBeNull();
    expect(screen.queryByText("->")).toBeNull();
  });
});

// ── the import plan ────────────────────────────────────────────────────────────────

import ImportPage from "@/pages/connect/Import";

const fetchMock = vi.fn();
function jsonRes(body: unknown) {
  return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
}
function planResponse(withNarrowing: boolean) {
  return {
    dry_run: true, applied: false, registry_version: 9,
    plan: {
      entries: [
        { kind: "model", key: "mockai/m-omni-1", action: "UPDATE",
          diff: { successor_model: { from: null, to: "m-text-2" } }, message: null, suggestion: null,
          warnings: withNarrowing
              ? ["successor lacks input modality 'image'", "successor lacks feature 'tools'"] : null },
        { kind: "model", key: "mockai/m-embed-3", action: "CREATE", diff: null, message: null,
          suggestion: null, warnings: null },
      ],
      creates: 1, updates: 1, unchanged: 0, errors: 0,
    },
  };
}

describe("Import plan - narrowing visible before apply", () => {
  beforeEach(() => {
    fetchMock.mockReset();
    vi.stubGlobal("fetch", fetchMock);
    document.cookie = "XSRF-TOKEN=tok; path=/";
  });
  afterEach(() => vi.unstubAllGlobals());

  async function reviewPlan(withNarrowing: boolean) {
    fetchMock.mockResolvedValue(jsonRes(planResponse(withNarrowing)));
    render(<MemoryRouter><ImportPage /></MemoryRouter>);
    const user = userEvent.setup();
    await user.click(screen.getByLabelText("Config file content"));
    await user.paste("providers: []");
    await user.click(screen.getByRole("button", { name: /check file/i }));
    await screen.findByText(/mockai \/ m-omni-1/);
  }

  it("a narrowing entry carries the chip (full list) and the Apply-gate warns with the count", async () => {
    await reviewPlan(true);
    const row = screen.getByTestId("plan-narrowing");
    expect(within(row).getByText(/successor narrows: image \(input\), tools/)).toBeInTheDocument();
    expect(screen.getByTestId("narrowing-gate"))
        .toHaveTextContent("1 entry narrows capability - review before applying");
  });

  it("no narrowing => no chip and NO gate line (silence at the plan level too)", async () => {
    await reviewPlan(false);
    expect(screen.queryByTestId("plan-narrowing")).toBeNull();
    expect(screen.queryByTestId("narrowing-gate")).toBeNull();
  });
});
