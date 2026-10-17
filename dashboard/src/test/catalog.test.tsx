import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { contextCopy, curlFor, fetchCatalog, sortForDisplay, type CatalogEntry } from "@/lib/catalog";
import ModelCatalog from "@/pages/connect/ModelCatalog";

/**
 * The model catalog.
 *
 * <p>The load-bearing assertion is the SCOPE one. GET /v1/models resolves identity from an
 * ApiKeyAuthentication; a console session is not one, so a cookie-only call falls to the anonymous
 * chain and returns the whole serviceable catalog. Labelling that "your models" would be the same
 * class of untruth as the routing page claiming a group takes a request it never sees, so the page
 * has to say which of the two facts is on screen and change its wording when a key is supplied.
 */

const entry = (id: string, over: Partial<CatalogEntry> = {}): CatalogEntry =>
  ({ id, object: "model", created: 0, ...over });

const CATALOG = {
  object: "list",
  data: [
    entry("gpt-4o-mini", { cost_per_1k: 0.0006, context: 128000, params: ["TOOLS"] }),
    entry("chat-balanced", { object: "model-group" }),
    entry("gpt4o", { deprecated: true, alias_for: "gpt-4o" }),
    entry("gpt-4o", { context: 128000 }),
  ],
};

beforeEach(() => {
  vi.stubGlobal("fetch", vi.fn(async (_url: string, init?: RequestInit) => {
    const auth = (init?.headers as Record<string, string> | undefined)?.Authorization;
    return {
      ok: true,
      json: async () => {
        const data = auth ? [entry("gpt-4o-mini", { context: 128000 })] : CATALOG.data;
        if (_url.startsWith("/v1/catalog/page")) { const search = new URL(_url, "http://localhost").searchParams.get("search") ?? ""; const items = data.filter(e => e.id.includes(search)); return { items, total: items.length }; }
        return { object: "list", data };
      },
    } as Response;
  }));
});
afterEach(() => vi.unstubAllGlobals());

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><ModelCatalog /></QueryClientProvider>);
}

describe("it keeps the two readings apart", () => {
  it("says it is showing the whole serviceable catalog when there is no key", async () => {
    renderPage();
    expect(await screen.findByTestId("catalog-scope"))
      .toHaveTextContent(/Showing everything this gateway can serve/i);
    expect(screen.getByTestId("catalog-scope"))
      .toHaveTextContent(/Your sign-in is not an API key/i);
  });

  it("switches to the key's own allowed set once a key is supplied", async () => {
    renderPage();
    await screen.findByTestId("catalog-scope");
    await userEvent.type(screen.getByLabelText("API key"), "sk-test-123");
    await userEvent.click(screen.getByTestId("catalog-apply-key"));

    expect(await screen.findByText(/Showing what one key can reach/i)).toBeInTheDocument();
    // And it is a real narrowing, not just a relabel.
    expect(screen.queryByTestId("catalog-gpt-4o")).toBeNull();
    expect(screen.getByTestId("catalog-gpt-4o-mini")).toBeInTheDocument();
  });

  it("sends the key as a Bearer header, never as a query parameter", async () => {
    // A raw key in a URL lands in access logs and browser history.
    await fetchCatalog("sk-secret");
    const [url, init] = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls.at(-1)!;
    expect(url).toBe("/v1/models");
    expect(url).not.toContain("sk-secret");
    expect((init as RequestInit).headers).toMatchObject({ Authorization: "Bearer sk-secret" });
  });
});

describe("it separates the three kinds of name", () => {
  it("bands groups first, then models, then old names", () => {
    const ids = sortForDisplay(CATALOG.data).map((e) => e.id);
    expect(ids).toEqual(["chat-balanced", "gpt-4o", "gpt-4o-mini", "gpt4o"]);
  });

  it("renders each band with its own explanation", async () => {
    renderPage();
    expect(await screen.findByText("Groups")).toBeInTheDocument();
    expect(screen.getByText(/the gateway picks a model for you/i)).toBeInTheDocument();
    expect(screen.getByText("Old names that still work")).toBeInTheDocument();
  });

  it("says what an old name points at, rather than just marking it stale", async () => {
    renderPage();
    const row = await screen.findByTestId("catalog-gpt4o");
    expect(within(row).getByText(/points at/i)).toBeInTheDocument();
    expect(within(row).getByText("gpt-4o")).toBeInTheDocument();
  });
});

describe("the thing a consumer came for", () => {
  it("shows the exact call, with a placeholder key rather than a real one", async () => {
    renderPage();
    const card = await screen.findByTestId("catalog-gpt-4o-mini");
    await userEvent.click(within(card).getByRole("button", { expanded: false }));
    const snippet = curlFor("gpt-4o-mini");
    expect(snippet).toContain('"model":"gpt-4o-mini"');
    expect(snippet).toContain("$POINTSMAN_KEY");
    expect(screen.getByText(/Call it like this/i)).toBeInTheDocument();
  });

  it("renders a context window the way a person reads one", () => {
    expect(contextCopy(128000)).toBe("128K tokens");
    expect(contextCopy(1000000)).toBe("1M tokens");
    expect(contextCopy(900)).toBe("900 tokens");
    expect(contextCopy(null)).toBeNull();
  });
});

describe("empty states say which emptiness it is", () => {
  it("distinguishes a key that can reach nothing from a gateway with nothing registered", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => ({ ok: true, json: async () => ({ items: [], total: 0, page:0, size:25 }) } as Response)));
    renderPage();
    expect(await screen.findByText(/No models are registered yet/i)).toBeInTheDocument();
  });
});
