/**
 * GR-7b — the guardrail-health page, built to the approved prototype. Pins:
 *  · M-NEVER-SUMMED-RENDER: the strip and cards render failed-open and failed-closed as SEPARATE
 *    figures; the sum of the two appears NOWHERE as a rendered number. Mutation: sum them into
 *    one figure → red.
 *  · M-TWO-EMPTIES-DISTINCT: watched-and-clean and nothing-to-watch are different silences with
 *    different copy and test ids, and neither is the EB fallback. Mutation: render one's copy for
 *    the other → red.
 *  · M-LEGEND-PRESENT: the sparkline's amber/blue encodes DIRECTION — the legend is visible, not
 *    inferred from color alone.
 *  · M-RECEIPT-VIA-OVERRIDE: the risk-receipt copy renders ONLY when open_via_override > 0 —
 *    a monitor-open card never shows the receipt. Mutation: render it unconditionally → red.
 *  · the storm predictor is DERIVED with its threshold visible (P6b chip doctrine); the
 *    MONITOR-open card carries the shadow-data-gap copy; the instance-local caveat rides the
 *    latency rows.
 */
import { describe, expect, it, vi, beforeEach } from "vitest";
import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import {
  headroom, lowHeadroom, LOW_HEADROOM_BELOW,
  type GuardrailHealthResponse, type GuardrailLatencyRow, type GuardrailRuleHealth,
} from "@/lib/guardrailHealth";

const { getMock } = vi.hoisted(() => ({ getMock: vi.fn() }));
vi.mock("@/lib/guardrailHealth", async (orig) => ({
  ...(await orig<typeof import("@/lib/guardrailHealth")>()),   // keep the derived rules under test
  guardrailHealth: { get: getMock },
}));

import GuardrailHealth from "@/pages/observe/GuardrailHealth";

function rule(over: Partial<GuardrailRuleHealth>): GuardrailRuleHealth {
  return {
    name: "pii", stages: ["input"], order: 250, enabled: true, mode: "enforce", external: true,
    fail_open_on_error: false,
    degradations: { failed_open: 0, failed_closed: 0, open_via_monitor: 0, open_via_override: 0 },
    buckets: [
      { start: "2026-07-23T00:00:00Z", failed_open: 0, failed_closed: 0 },
      { start: "2026-07-23T03:00:00Z", failed_open: 0, failed_closed: 0 },
    ],
    activity: {
      block: { input: 0, output: 0 }, flag: { input: 0, output: 0 }, redact: { input: 0, output: 0 },
    },
    flag_attribution: [],
    earliest_flag: null,
    ...over,
  };
}

function latencyRow(over: Partial<GuardrailLatencyRow>): GuardrailLatencyRow {
  return { name: "pii", p50_ms: 240, p99_ms: 610, timeout_ms: 3000, scope: "instance", ...over };
}

function response(over: Partial<GuardrailHealthResponse>): GuardrailHealthResponse {
  return {
    window_hours: 24, bucket_hours: 3,
    scopes: {
      counts: "cluster-wide - audit-backed rows, exact (sampling-exempt), not sampled",
      latency: "this-instance - process-local metrics registry",
    },
    rules: [], latency: [],
    summary: { rules_enabled: 0, enforce: 0, monitor: 0, external_rules: 0, events_open: 0, events_closed: 0 },
    audit_sample_rate: 1.0, exact: true,
    ...over,
  };
}

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter><GuardrailHealth /></MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => getMock.mockReset());

// ── the derived storm rule — unit, threshold visible ─────────────────────────────────

describe("storm predictor - derived, threshold exported", () => {
  it("headroom is the budget fraction above p99; null p99 -> null, never a fabricated number", () => {
    expect(headroom(2950, 3000)).toBeCloseTo(1 - 2950 / 3000, 9);
    expect(headroom(null, 3000)).toBeNull();
  });

  it("lowHeadroom fires only when headroom is KNOWN and under the exported threshold", () => {
    expect(lowHeadroom(2950, 3000)).toBe(true);          // ~1.7% < 10%
    expect(lowHeadroom(610, 3000)).toBe(false);          // ~80%
    expect(lowHeadroom(null, 3000)).toBe(false);         // unknown is never a storm
    expect(LOW_HEADROOM_BELOW).toBeGreaterThan(0);       // the threshold is a visible export
  });
});

// ── M-NEVER-SUMMED-RENDER ────────────────────────────────────────────────────────────

describe("M-NEVER-SUMMED-RENDER: open and closed are never one number", () => {
  it("renders the split in the strip and the card - and the sum appears nowhere", async () => {
    // 9 open + 22 closed: the sum (31) must not exist as a rendered figure anywhere
    getMock.mockResolvedValue(response({
      rules: [rule({
        degradations: { failed_open: 9, failed_closed: 22, open_via_monitor: 9, open_via_override: 0 },
        mode: "monitor",
      })],
      latency: [latencyRow({})],
      summary: { rules_enabled: 1, enforce: 0, monitor: 1, external_rules: 1, events_open: 9, events_closed: 22 },
    }));
    const { container } = renderPage();

    const strip = await screen.findByTestId("gh-strip-split");
    expect(strip.textContent).toContain("9");
    expect(strip.textContent).toContain("22");
    expect(strip.textContent).toMatch(/failed open/);
    expect(strip.textContent).toMatch(/failed closed/);

    expect(container.textContent).not.toMatch(/\b31\b/);   // the sum is nowhere
  });
});

// ── M-TWO-EMPTIES-DISTINCT ───────────────────────────────────────────────────────────

describe("M-TWO-EMPTIES-DISTINCT: two silences, neither the EB fallback", () => {
  it("watched-and-clean: externals configured, zero events -> the good silence, headroom visible", async () => {
    getMock.mockResolvedValue(response({
      rules: [rule({})],
      latency: [latencyRow({})],
      summary: { rules_enabled: 1, enforce: 1, monitor: 0, external_rules: 1, events_open: 0, events_closed: 0 },
    }));
    renderPage();

    const clean = await screen.findByTestId("gh-empty-clean");
    expect(clean.textContent).toContain("No degradation in this window");
    expect(screen.queryByTestId("gh-empty-nothing")).toBeNull();
    expect(clean.textContent).not.toContain("Nothing here can degrade yet");
    // healthy never hides about-to-storm: the latency rows stay on screen
    expect(screen.getByTestId("gh-latency-pii")).toBeTruthy();
    // and neither silence is the EB fallback
    expect(screen.queryByTestId("page-render-error")).toBeNull();
  });

  it("nothing-to-watch: no externals, zero events -> the other silence, distinct copy", async () => {
    getMock.mockResolvedValue(response({
      rules: [rule({ external: false, name: "blocked-pattern" })],
      summary: { rules_enabled: 1, enforce: 1, monitor: 0, external_rules: 0, events_open: 0, events_closed: 0 },
    }));
    renderPage();

    const nothing = await screen.findByTestId("gh-empty-nothing");
    expect(nothing.textContent).toContain("Nothing here can degrade yet");
    expect(screen.queryByTestId("gh-empty-clean")).toBeNull();
    expect(nothing.textContent).not.toContain("No degradation in this window");
    expect(screen.queryByTestId("page-render-error")).toBeNull();
  });
});

// ── M-LEGEND-PRESENT + the card stories ──────────────────────────────────────────────

describe("degraded cards", () => {
  const degradedResponse = () => response({
    rules: [
      rule({
        name: "pii",
        degradations: { failed_open: 0, failed_closed: 19, open_via_monitor: 0, open_via_override: 0 },
        buckets: [
          { start: "2026-07-23T00:00:00Z", failed_open: 0, failed_closed: 3 },
          { start: "2026-07-23T03:00:00Z", failed_open: 0, failed_closed: 16 },
        ],
      }),
      rule({
        name: "openai-moderation", mode: "monitor",
        degradations: { failed_open: 9, failed_closed: 0, open_via_monitor: 9, open_via_override: 0 },
      }),
      rule({
        name: "webhook", fail_open_on_error: true,
        degradations: { failed_open: 3, failed_closed: 0, open_via_monitor: 0, open_via_override: 3 },
      }),
    ],
    latency: [latencyRow({ name: "pii", p50_ms: 2310, p99_ms: 2950 })],
    summary: { rules_enabled: 3, enforce: 2, monitor: 1, external_rules: 3, events_open: 12, events_closed: 19 },
  });

  it("M-LEGEND-PRESENT: the sparkline legend names both directions explicitly", async () => {
    getMock.mockResolvedValue(degradedResponse());
    renderPage();
    const legend = await screen.findByTestId("gh-spark-legend");
    expect(legend.textContent).toContain("failed open");
    expect(legend.textContent).toContain("failed closed");
  });

  it("M-RECEIPT-VIA-OVERRIDE: the receipt renders on the override card ONLY", async () => {
    getMock.mockResolvedValue(degradedResponse());
    renderPage();
    await screen.findByTestId("gh-spark-legend");

    // exactly one card carries the receipt — the one with open_via_override > 0
    expect(screen.getAllByText(/This is the receipt/)).toHaveLength(1);
    expect(screen.getByText(/This is the receipt/).textContent).toContain("fail_open_on_error");
    expect(screen.getByText(/\(by override\)/)).toBeTruthy();
    // the monitor-open card tells the shadow-data story instead
    expect(screen.getByText(/missing from your shadow data/)).toBeTruthy();
    // and the override chip names the standing state
    expect(screen.getByText(/fail-open override ACTIVE/)).toBeTruthy();
  });

  it("no receipt without via=override: a monitor-only degradation never shows receipt copy", async () => {
    const r = degradedResponse();
    r.rules = r.rules.filter((x) => x.name !== "webhook");
    getMock.mockResolvedValue(r);
    renderPage();
    await screen.findByTestId("gh-spark-legend");
    expect(screen.queryByText(/This is the receipt/)).toBeNull();
    expect(screen.queryByText(/\(by override\)/)).toBeNull();
  });

  it("the storm predictor renders with its threshold named; the instance-local caveat rides the row", async () => {
    getMock.mockResolvedValue(degradedResponse());
    renderPage();
    const storm = await screen.findByTestId("gh-storm");
    expect(storm.textContent).toContain(`${Math.round(LOW_HEADROOM_BELOW * 100)}%`);
    expect(storm.textContent).toContain("storm predictor");
    expect(screen.getByTestId("gh-latency-pii").textContent).toContain("this instance only");
    expect(screen.getByTestId("gh-latency-pii").textContent).toContain("timeout-ms 3000");
  });

  it("null percentiles render as 'no calls yet', never a fabricated 0", async () => {
    const r = degradedResponse();
    r.latency = [latencyRow({ name: "pii", p50_ms: null, p99_ms: null })];
    getMock.mockResolvedValue(r);
    renderPage();
    const row = await screen.findByTestId("gh-latency-pii");
    expect(row.textContent).toContain("no calls on this instance yet");
    expect(screen.queryByTestId("gh-storm")).toBeNull();   // unknown is never a storm
  });
});
