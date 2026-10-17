import { providerPage } from "./registryPageFixture";
/**
 * Providers page + wizard + quirks, driven against a stubbed fetch:
 *  · credential_resolves=false → amber chip naming the env var;
 *  · the Test button re-probes and reflects the new status;
 *  · Ruling A: the wizard reaches a created+enabled provider via
 *    create-disabled → probe → enable;
 *  · Ruling B: toggling a curated quirk yields the right quirks map + the
 *    "why" copy renders.
 *
 * Mutations: (chip) invert the resolves branch → amber test reddens;
 * (wizard) skip the enable PUT → the "live" assertion reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import Providers from "@/pages/connect/Providers";
import { QuirksEditor } from "@/components/registry/QuirksEditor";
import type { Quirks } from "@/lib/registry";
import { useState } from "react";

const fetchMock = vi.fn();

function client() {
  return new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
}
function renderWith(ui: React.ReactElement) {
  // MemoryRouter: the wizard's done-step now navigates onward to /connect/keys (P3, ruling C).
  return render(
    <QueryClientProvider client={client()}>
      <MemoryRouter>{ui}</MemoryRouter>
    </QueryClientProvider>
  );
}
function json(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

const PROVIDER = (over: Record<string, unknown> = {}) => ({
  revision: "0", id: "p1", name: "deepseek", adapter_type: "openai_compatible", base_url: "https://api.deepseek.com",
  credential_ref: "env:DEEPSEEK_API_KEY", credential_resolves: true, quirks: {}, extra_headers: null,
  timeout_ms: 30000, enabled: false, probe_status: null, probe_at: null, ...over,
});

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

/** Route GET providers → provs, GET models → [], and let mutations resolve. */
function stub(provs: unknown[], onMutate?: (url: string, init: RequestInit) => Response) {
  fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
    const method = (init.method ?? "GET").toUpperCase();
    if (url.endsWith("/admin/registry/models")) return Promise.resolve(json(200, []));
    if (url.includes("/admin/registry/providers/page?") && method === "GET") return Promise.resolve(json(200, providerPage(url, provs)));
    if (onMutate) return Promise.resolve(onMutate(url, init));
    return Promise.resolve(json(200, {}));
  });
}

describe("credential chip", () => {
  it("credential_resolves=false -> amber chip naming the env var", async () => {
    stub([PROVIDER({ credential_resolves: false })]);
    renderWith(<Providers />);
    const chip = await screen.findByTestId("credential-chip-missing");
    expect(chip).toHaveTextContent("env missing");
    expect(chip).toHaveTextContent("env:DEEPSEEK_API_KEY");
  });

  it("no credential_ref (built-in adapter) -> says the key comes from the adapter env and is not checked, never 'no credential'", async () => {
    stub([PROVIDER({ credential_ref: null, credential_resolves: true })]);
    renderWith(<Providers />);
    expect(await screen.findByTestId("credential-chip-adapter")).toHaveTextContent("adapter env key - not checked");
    expect(screen.queryByText("no credential")).not.toBeInTheDocument();
  });

  it("credential_resolves=true -> green 'env set' chip", async () => {
    stub([PROVIDER({ credential_resolves: true })]);
    renderWith(<Providers />);
    expect(await screen.findByTestId("credential-chip-ok")).toHaveTextContent("env set");
  });
});

describe("the Test button re-probes", () => {
  it("clicking Test calls probe and reflects the new status", async () => {
    let probeCalled = false;
    stub([PROVIDER({ probe_status: null })], (url, init) => {
      if (url.endsWith("/probe") && (init.method ?? "").toUpperCase() === "POST") {
        probeCalled = true;
        return json(200, PROVIDER({ probe_status: "ok", probe_at: new Date().toISOString() }));
      }
      return json(200, {});
    });
    renderWith(<Providers />);
    const user = userEvent.setup();
    await screen.findByText("deepseek");
    // after the probe, the list refetches; make the refetch return the probed row
    fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
      const method = (init.method ?? "GET").toUpperCase();
      if (url.endsWith("/admin/registry/models")) return Promise.resolve(json(200, []));
      if (url.includes("/admin/registry/providers/page?") && method === "GET")
        return Promise.resolve(json(200, providerPage(url, [PROVIDER({ probe_status: "ok", probe_at: new Date().toISOString() })])));
      if (url.endsWith("/probe")) { probeCalled = true; return Promise.resolve(json(200, {})); }
      return Promise.resolve(json(200, {}));
    });
    await user.click(screen.getByRole("button", { name: "Test" }));
    await waitFor(() => expect(probeCalled).toBe(true));
    expect(await screen.findByTestId("probe-chip-ok")).toBeInTheDocument();
  });
});

describe("Ruling A - the first-provider wizard", () => {
  it("reaches a live provider via create-disabled -> probe -> enable", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> }[] = [];
    // empty list → wizard empty state
    fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
      const method = (init.method ?? "GET").toUpperCase();
      const body = init.body ? JSON.parse(init.body as string) : {};
      if (url.endsWith("/admin/registry/models")) return Promise.resolve(json(200, []));
      if (url.includes("/admin/registry/providers/page?") && method === "GET") return Promise.resolve(json(200, providerPage(url, [])));
      calls.push({ url, method, body });
      if (method === "POST" && url.endsWith("/admin/registry/providers"))
        return Promise.resolve(json(201, PROVIDER({ enabled: false, probe_status: null })));
      if (url.endsWith("/probe"))
        return Promise.resolve(json(200, PROVIDER({ probe_status: "ok", probe_at: new Date().toISOString() })));
      if (method === "PATCH")
        return Promise.resolve(json(200, PROVIDER({ enabled: true, probe_status: "ok" })));
      return Promise.resolve(json(200, {}));
    });

    renderWith(<Providers />);
    const user = userEvent.setup();

    await user.click(await screen.findByRole("button", { name: /connect a provider/i }));
    // step 1: name + continue
    await user.type(await screen.findByLabelText("Name"), "deepseek");
    await user.click(screen.getByRole("button", { name: /continue/i }));
    // step 2: create & probe
    await user.click(await screen.findByRole("button", { name: /create & probe/i }));
    // step 3: run probe, then enable
    await user.click(await screen.findByRole("button", { name: /run probe|probe again/i }));
    await user.click(await screen.findByRole("button", { name: /enable provider/i }));

    // the payoff
    expect(await screen.findByText(/is live/i)).toBeInTheDocument();
    // create was disabled, PUT enabled it
    const create = calls.find((c) => c.method === "POST" && c.url.endsWith("/providers"));
    const enable = calls.find((c) => c.method === "PATCH");
    expect(create?.body.enabled).toBe(false);
    expect(enable?.body).toEqual({expected_revision:"0",enabled:true});
  });
});

describe("Ruling B - curated quirks editor", () => {
  it("toggling a curated quirk produces the right quirks map + the why copy renders", async () => {
    function Harness() {
      const [q, setQ] = useState<Quirks>({});
      return (
        <div>
          <QuirksEditor value={q} onChange={setQ} />
          <output data-testid="q">{JSON.stringify(q)}</output>
        </div>
      );
    }
    renderWith(<Harness />);
    const user = userEvent.setup();

    // the "why" explanatory copy is present (not raw JSON first)
    expect(screen.getByText(/stream_options\.include_usage/)).toBeInTheDocument();

    await user.click(screen.getByLabelText("Request token usage on streams"));
    await waitFor(() =>
      expect(JSON.parse(screen.getByTestId("q").textContent!)).toEqual({ streamUsage: "stream_options" }));
  });

  it("the reasoning-tokens dialect quirk toggles on and off, default off (included dialect)", async () => {
    function Harness() {
      const [q, setQ] = useState<Quirks>({});
      return (
        <div>
          <QuirksEditor value={q} onChange={setQ} />
          <output data-testid="q">{JSON.stringify(q)}</output>
        </div>
      );
    }
    renderWith(<Harness />);
    const user = userEvent.setup();

    const toggle = screen.getByLabelText("Reasoning tokens outside completion_tokens");
    await user.click(toggle);
    await waitFor(() =>
      expect(JSON.parse(screen.getByTestId("q").textContent!)).toEqual({
        reasoningTokens: "excluded_from_completion",
      }));
    // off again = absent, not "included_in_completion": the default dialect is the
    // no-op and must not be written to the row
    await user.click(toggle);
    await waitFor(() =>
      expect(JSON.parse(screen.getByTestId("q").textContent!)).toEqual({}));
  });

  it("the xAI Grok preset carries the excluded reasoning dialect and requests stream usage", async () => {
    const { QUIRK_PRESETS } = await import("@/components/registry/QuirksEditor");
    expect(QUIRK_PRESETS["xAI Grok"]).toEqual({
      reasoningTokens: "excluded_from_completion",
      streamUsage: "stream_options",
    });
  });
});


describe("provider workspace views", () => {
  it("switches between cards and the table without changing the registry", async () => {
    stub([PROVIDER()]); renderWith(<Providers />);
    await screen.findByRole("button", { name: "Configure deepseek" });
    expect(screen.getByRole("button", { name: "Cards" })).toHaveAttribute("aria-pressed", "true");
    await userEvent.click(screen.getByRole("button", { name: "Table" }));
    expect(screen.getByRole("table")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "deepseek enabled" })).not.toBeChecked();
    await userEvent.click(screen.getByRole("button", { name: "Cards" }));
    expect(screen.getByRole("button", { name: "Configure deepseek" })).toBeInTheDocument();
    expect(fetchMock.mock.calls.every(([, init]) => !init?.method || init.method === "GET")).toBe(true);
  });
  it("opens the real edit form from a provider card", async () => {
    stub([PROVIDER()]); renderWith(<Providers />);
    await userEvent.click(await screen.findByRole("button", { name: "Configure deepseek" }));
    expect(screen.getByRole("heading", { name: "Edit deepseek" })).toBeInTheDocument();
  });
  it("shows the paged count without fetching the full model inventory", async () => {
    stub([PROVIDER()]); renderWith(<Providers />);
    await screen.findByText("Registered models");
    expect(fetchMock.mock.calls.some(([url]) => url.endsWith("/admin/registry/models"))).toBe(false);
    expect(screen.getByText("Registered models").nextElementSibling).toHaveTextContent("0");
  });
});

it("uses a bounded table for 200 providers and finds a provider beyond the first page", async () => {
  stub(Array.from({ length: 200 }, (_, i) => PROVIDER({ id: `p${i}`, name: `provider-${String(i).padStart(3, "0")}` })));
  renderWith(<Providers />);
  await screen.findByText("provider-000");
  expect(screen.getAllByRole("row")).toHaveLength(26);
  expect(screen.queryByText("provider-199")).not.toBeInTheDocument();
  await userEvent.type(screen.getByRole("searchbox", { name: "Search providers" }), "provider-199");
  expect(await screen.findByText("provider-199")).toBeInTheDocument();
  expect(screen.getAllByRole("row")).toHaveLength(2);
  expect(fetchMock.mock.calls.every(([, init]) => !init?.method || init.method === "GET")).toBe(true);
});
