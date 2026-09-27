/**
 * Phase 3 FE — the cache pair-probe panel (Control > Cache). Pins:
 *  · M-PROBE-NO-AUTORUN: no probe request fires until the operator clicks Probe — typing is free.
 *  · M-PROBE-SERVER-NUMBERS: the similarity, threshold and verdict on screen are the server's own
 *    values formatted, never a client-side computation — the panel renders exactly what the wire
 *    said, including the composed rejected-by-verifier case the wire distinguishes.
 *  · M-PROBE-GATE-NAMES-TEXT: a gate verdict names WHICH text fired it, and no number renders past
 *    a fired gate (null means null, not zero).
 *  · M-PROBE-HONEST-ABSENCE: on a gateway without the endpoint (404) the panel says exactly that —
 *    it never degrades to a guessed similarity.
 *  · The disabled-cache note renders only when the wire says cache_enabled: false.
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ApiError } from "@/lib/api";
import type { CacheProbeResponse } from "@/lib/control";

const { effectiveMock, probeMock } = vi.hoisted(() => ({
  effectiveMock: vi.fn(),
  probeMock: vi.fn(),
}));
vi.mock("@/lib/control", async (orig) => ({
  ...(await orig<typeof import("@/lib/control")>()),
  control: { effective: effectiveMock, cacheProbe: probeMock },
}));

import ControlCache from "@/pages/control/Cache";

const EFFECTIVE = { routing: [], guardrails: [], budgets: [], cache: [] };

function probeResponse(over: Partial<CacheProbeResponse> = {},
                       semanticOver: Partial<CacheProbeResponse["semantic"]> = {}): CacheProbeResponse {
  return {
    cache_enabled: true, identical: false, threshold: 0.92, verification: "lexical",
    embedder: "text:hashing-text-v1:384:winf",
    semantic: { outcome: "consulted", gated_text: null, similarity: 0.937,
      clears_threshold: true, verifier_accepts: true, would_hit: true, ...semanticOver },
    ...over,
  };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><ControlCache /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.clearAllMocks();
  effectiveMock.mockResolvedValue(EFFECTIVE);
});

describe("the cache pair-probe panel", () => {
  it("M-PROBE-NO-AUTORUN: renders with no probe request until Probe is clicked", async () => {
    renderPage();
    expect(await screen.findByTestId("cache-probe-panel")).toBeInTheDocument();
    expect(probeMock).not.toHaveBeenCalled();

    probeMock.mockResolvedValue(probeResponse());
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));
    expect(probeMock).toHaveBeenCalledTimes(1);
  });

  it("M-PROBE-SERVER-NUMBERS: renders the server's similarity, threshold and hit verdict verbatim", async () => {
    probeMock.mockResolvedValue(probeResponse());
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    expect(await screen.findByTestId("cache-probe-similarity")).toHaveTextContent("93.7% similar");
    expect(screen.getByTestId("cache-probe-threshold")).toHaveTextContent("at least 92%");
    expect(screen.getByTestId("cache-probe-verdict")).toHaveTextContent("Would hit");
    // the texts the operator typed are what was sent - a, then b
    expect(probeMock).toHaveBeenCalledWith(
      "What is your refund policy for annual plans?",
      "How do I get my money back on a yearly subscription?");
  });

  it("renders the composed rejected-by-verifier verdict the wire distinguishes", async () => {
    probeMock.mockResolvedValue(probeResponse({}, {
      similarity: 0.951, clears_threshold: true, verifier_accepts: false, would_hit: false,
    }));
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    const verdict = await screen.findByTestId("cache-probe-verdict");
    expect(verdict).toHaveTextContent("rejected by the verifier");
    expect(screen.getByTestId("cache-probe-similarity")).toHaveTextContent("95.1% similar");
  });

  it("renders the identical-texts L1 verdict", async () => {
    probeMock.mockResolvedValue(probeResponse({ identical: true }, { similarity: 1.0 }));
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    expect(await screen.findByTestId("cache-probe-verdict"))
      .toHaveTextContent("Byte-identical: L1 serves the repeat");
  });

  it("M-PROBE-GATE-NAMES-TEXT: a short text B names itself and shows no similarity", async () => {
    probeMock.mockResolvedValue(probeResponse({}, {
      outcome: "skipped-short", gated_text: "b", similarity: null,
      clears_threshold: null, verifier_accepts: null, would_hit: null,
    }));
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    const verdict = await screen.findByTestId("cache-probe-verdict");
    expect(verdict).toHaveTextContent("Text B is under the minimum prompt length");
    expect(screen.queryByTestId("cache-probe-similarity")).not.toBeInTheDocument();
    // the threshold is always reported - it is the bar the pair would face
    expect(screen.getByTestId("cache-probe-threshold")).toBeInTheDocument();
  });

  it("M-PROBE-HONEST-ABSENCE: a 404 reads as the endpoint not being served, never a guess", async () => {
    probeMock.mockRejectedValue(new ApiError(404, "Not Found", null, null));
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    const absent = await screen.findByTestId("cache-probe-absent");
    expect(absent).toHaveTextContent("does not serve");
    expect(absent).toHaveTextContent("/admin/cache/probe");
    expect(screen.queryByTestId("cache-probe-result")).not.toBeInTheDocument();
  });

  it("the disabled-cache note renders only when the wire says the cache is off", async () => {
    probeMock.mockResolvedValue(probeResponse({ cache_enabled: false }));
    renderPage();
    await screen.findByTestId("cache-probe-panel");
    await userEvent.click(screen.getByRole("button", { name: "Probe" }));

    expect(await screen.findByTestId("cache-probe-disabled-note"))
      .toHaveTextContent("The cache is off right now");
  });
});
