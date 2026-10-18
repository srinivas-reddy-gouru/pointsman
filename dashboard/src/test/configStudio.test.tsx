import { afterEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { parse } from "yaml";
import { control, type ConfigEntry, type EffectiveConfig } from "@/lib/control";
import { budgetForecast, exportDraft, parseDraft, reviewDraft } from "@/lib/configStudio";
import ConfigurationStudio from "@/pages/control/ConfigurationStudio";
import { WorkspaceTools } from "@/shell/WorkspaceTools";
import { NAV_SECTIONS } from "@/shell/nav";
import { PAGE_GUIDES } from "@/shell/pageGuides";

const entry = (key: string, value: unknown): ConfigEntry => ({ key, value, source: "yaml", mutability: "boot", description: "A configuration setting." });
const threshold = entry("pointsman.cache.modalities.text.threshold", 0.95);
const enabled = entry("pointsman.cache.enabled", true);
const config: EffectiveConfig = { routing: [], guardrails: [], budgets: [], cache: [threshold, enabled] };
afterEach(() => vi.restoreAllMocks());

describe("configuration draft boundaries", () => {
  it.each(["", " ", "NaN", "Infinity", "0", "-1", "1.01"])("refuses invalid threshold %s", (raw) => {
    expect(parseDraft(threshold, raw).error).toBeTruthy();
  });
  it.each(["0", "1.5", "2147483648"])("keeps Java integer settings within the server domain: %s", (raw) => {
    expect(parseDraft(entry("pointsman.cache.min-prompt-chars", 10), raw).error).toBeTruthy();
  });
  it("does not treat derived counts or structured projections as writable properties", () => {
    expect(parseDraft(entry("pointsman.jev.allowed-tenant-count", 2), "3").error).toBeTruthy();
    expect(parseDraft(entry("pointsman.routing.groups.demo", {}), "3").error).toBeTruthy();
  });
  it("exports only explicitly drafted properties with typed false and a deployment warning", () => {
    const yaml = exportDraft(config, { [enabled.key]: { before: true, raw: "false" } });
    expect(parse(yaml)).toEqual({ [enabled.key]: false });
    expect(yaml).toContain("NOT APPLIED");
    expect(yaml).toContain("partial file");
  });
  it("refuses stale baselines, removed properties, invalid and empty drafts", () => {
    const drafts = { [threshold.key]: { before: 0.8, raw: "0.99" } };
    expect(reviewDraft(config, drafts)[0].conflict).toBe(true);
    expect(() => exportDraft(config, drafts)).toThrow();
    expect(() => exportDraft({ ...config, cache: [] }, drafts)).toThrow();
    expect(() => exportDraft(config, { [threshold.key]: { before: 0.95, raw: "" } })).toThrow();
    expect(() => exportDraft(config, {})).toThrow();
  });
  it("handles exhausted and zero-rate example budgets without infinite days or an empty meter", () => {
    expect(budgetForecast(0, 10, 1)).toEqual({ remaining: 0, days: 0, usedPercent: 100 });
    expect(budgetForecast(100, 20, 0).days).toBeNull();
  });
});

function mountStudio(initialEntry = "/control/studio?area=cache") {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[initialEntry]}><ConfigurationStudio /></MemoryRouter></QueryClientProvider>);
  return client;
}

describe("configuration studio interaction", () => {
  it("explains its workspace and updates the local session count from real drafts", async () => {
    vi.spyOn(control, "effective").mockResolvedValue(config);
    const client = mountStudio();
    const input = await screen.findByLabelText(/Try a different value/);
    const session = screen.getByRole("complementary", { name: "Configuration draft workflow" });
    expect(session).toHaveTextContent("2 reported settings");
    expect(session).toHaveTextContent("0 draft changes");
    const nav = screen.getByRole("navigation", { name: "Choose a control workspace" });
    expect(within(nav).getAllByRole("link")).toHaveLength(3);
    expect(within(nav).getByRole("link", { name: /Configuration Studio/ })).toHaveAttribute("aria-current", "page");
    await userEvent.clear(input); await userEvent.type(input, "0.99");
    expect(session).toHaveTextContent("1 draft change");
    expect(session).toHaveTextContent("gateway unchanged");
    client.clear();
  });

  it("shows the captured rule source and restart requirement in setting details without a draft editor", async () => {
    const loaded: ConfigEntry = {...entry("pointsman.ratelimit.global-rpm",100),source:"runtime-holder",mutability:"boot",description:"Loaded rule window: rolling 1 minute; restart required."};
    vi.spyOn(control,"effective").mockResolvedValue({...config, cache:[], budgets:[loaded]});
    const client=mountStudio("/control/studio?area=budgets");
    expect(await screen.findByText("Loaded platform rules")).toBeVisible();
    expect(screen.queryByText("Built-in default")).not.toBeInTheDocument();
    expect(screen.queryByLabelText(/Try a different value/)).not.toBeInTheDocument();
    expect(screen.getAllByText("Restart required").length).toBeGreaterThan(0);
    client.clear();
  });
  it("reviews a local draft and retains it when refresh fails, while blocking export", async () => {
    const read = vi.spyOn(control, "effective").mockResolvedValue(config);
    const user = userEvent.setup();
    const client = mountStudio();
    const input = await screen.findByLabelText(/Try a different value/);
    await user.clear(input); await user.type(input, "0.99");
    await user.click(screen.getByRole("button", { name: "Review 1 change" }));
    expect(parse((screen.getByLabelText(/Partial YAML/) as HTMLTextAreaElement).value)).toEqual({ [threshold.key]: 0.99 });
    await user.keyboard("{Escape}");
    read.mockRejectedValue(new Error("offline"));
    await user.click(screen.getByRole("button", { name: "Fetch current values" }));
    await screen.findByText("Could not load current configuration");
    expect(screen.getByLabelText(/Try a different value/)).toHaveValue("0.99");
    await user.click(screen.getByRole("button", { name: "Review 1 change" }));
    expect(screen.getByRole("button", { name: "Download draft" })).toBeDisabled();
    expect(screen.queryByLabelText(/Partial YAML/)).not.toBeInTheDocument();
    client.clear();
  });
  it("detects a changed baseline on refresh and allows an explicit reset", async () => {
    const read = vi.spyOn(control, "effective").mockResolvedValue(config);
    const user = userEvent.setup(); const client = mountStudio();
    const input = await screen.findByLabelText(/Try a different value/);
    await user.clear(input); await user.type(input, "0.99");
    read.mockResolvedValue({ ...config, cache: [{ ...threshold, value: 0.96 }, enabled] });
    await user.click(screen.getByRole("button", { name: "Fetch current values" }));
    await screen.findByText(/gateway value changed after this draft began/);
    await user.click(screen.getByRole("button", { name: "Reset to current value" }));
    expect(screen.getByLabelText(/Try a different value/)).toHaveValue("0.96");
    expect(screen.getByRole("button", { name: /Review.*changes/ })).toBeDisabled();
    client.clear();
  });
  it("finds settings outside the selected area and gives an actionable empty result", async () => {
    vi.spyOn(control, "effective").mockResolvedValue(config);
    const user = userEvent.setup(); const client = mountStudio();
    await screen.findByLabelText("Search settings");
    await user.click(screen.getByRole("button", { name: /Routing/ }));
    await user.type(screen.getByLabelText("Search settings"), "Similarity");
    expect(screen.getByRole("heading", { name: "Similarity threshold" })).toBeInTheDocument();
    await user.clear(screen.getByLabelText("Search settings"));
    await user.type(screen.getByLabelText("Search settings"), "nothing matches");
    expect(screen.getByText(/No settings match/)).toBeInTheDocument();
    client.clear();
  });
});

describe("workspace guidance", () => {
  it("covers every navigable page", () => {
    for (const page of NAV_SECTIONS.flatMap((s) => s.pages)) expect(PAGE_GUIDES[page.path], page.path).toBeDefined();
  });
  it("keeps admin configuration out of viewer task search and supports the keyboard shortcut", async () => {
    const user = userEvent.setup();
    render(<MemoryRouter><WorkspaceTools pathname="/observe/requests" me={{ accountId: "v", username: "viewer", role: "VIEWER", orgId: "o", workspaces: [] }} /></MemoryRouter>);
    await user.keyboard("{Control>}k{/Control}");
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).queryByRole("link", { name: /Configuration studio/ })).not.toBeInTheDocument();
    expect(within(dialog).getByRole("link", { name: /Requests/ })).toBeInTheDocument();
    await user.type(within(dialog).getByRole("searchbox"), "configuration studio");
    await waitFor(() => expect(within(dialog).getByRole("status")).toHaveTextContent("No matching pages"));
  });
});
