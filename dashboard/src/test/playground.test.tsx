import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import Playground from "@/pages/connect/Playground";

/**
 * The playground.
 *
 * <p>What is pinned is the honesty, not the layout: that the page warns a real request is about to
 * be billed BEFORE the button, that the key never reaches a URL, that the model list is read with
 * the key rather than shown as the whole catalog, and that the route is rendered from real response
 * headers so an absent stage reads as no evidence rather than as "did not happen".
 */

const CATALOG = {
  object: "list",
  data: [
    { id: "chat-balanced", object: "model-group", created: 0 },
    { id: "gpt-4o-mini", object: "model", created: 0 },
    { id: "gpt4o", object: "model", created: 0, deprecated: true, alias_for: "gpt-4o" },
  ],
};

const COMPLETION_HEADERS: Record<string, string> = {
  "X-Requested-Model": "chat-balanced",
  "X-Resolved-Model": "gpt-4o-mini",
  "X-Model-Resolution": "group chat-balanced",
  "X-Served-Provider": "openai",
  "X-Cache": "MISS",
  "X-Provider-Model": "gpt-4o-mini-2026-07-18",
  "X-Trace-Id": "trace-abcdef123456",
};

let calls: { url: string; init?: RequestInit }[] = [];

beforeEach(() => {
  calls = [];
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    calls.push({ url, init });
    if (url === "/v1/models") {
      return { ok: true, json: async () => CATALOG } as Response;
    }
    return {
      ok: true, status: 200,
      headers: { get: (k: string) => COMPLETION_HEADERS[k] ?? null },
      json: async () => ({
        model: "gpt-4o-mini",
        choices: [{ message: { role: "assistant", content: "It routes your requests." } }],
        usage: { prompt_tokens: 18, completion_tokens: 27, total_tokens: 45 },
      }),
    } as unknown as Response;
  }));
});
afterEach(() => vi.unstubAllGlobals());

function renderPage() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={qc}><Playground /></QueryClientProvider>);
}

const withKey = async () => {
  renderPage();
  await userEvent.type(await screen.findByLabelText("API key"), "sk-test-123");
  await userEvent.click(screen.getByTestId("playground-use-key"));
};

describe("it says what it is about to do", () => {
  it("warns that the request is real and billed, before the send button", async () => {
    renderPage();
    expect(await screen.findByTestId("playground-real"))
      .toHaveTextContent(/reaches a provider, costs real money/i);
  });

  it("will not send without a key, because there is nothing to bill", async () => {
    renderPage();
    expect(await screen.findByRole("button", { name: /^Send$/ })).toBeDisabled();
    expect(screen.getByText(/A key is needed - this is a real call/i)).toBeInTheDocument();
  });
});

describe("the model list is what the key can reach", () => {
  it("reads the catalog WITH the key, not the anonymous one", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    const keyed = calls.filter((c) => c.url === "/v1/models" && c.init?.headers);
    expect(keyed.some((c) => (c.init!.headers as Record<string, string>).Authorization
      === "Bearer sk-test-123")).toBe(true);
  });

  it("leaves old names out of the picker - they work, but nobody should pick one here", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    expect(screen.queryByRole("option", { name: /^gpt4o/ })).toBeNull();
  });

  it("marks which entries are groups, since a group means the gateway chooses", async () => {
    await withKey();
    expect(await screen.findByRole("option", { name: /chat-balanced\s+\(group\)/ })).toBeInTheDocument();
  });
});

describe("sending", () => {
  it("puts the key in a header and never in the URL", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");

    const post = calls.find((c) => c.url === "/v1/chat/completions")!;
    expect(post.url).not.toContain("sk-test-123");
    expect((post.init!.headers as Record<string, string>).Authorization).toBe("Bearer sk-test-123");
  });

  it("shows the answer with its token usage", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));

    const answer = await screen.findByTestId("playground-answer");
    expect(within(answer).getByText("It routes your requests.")).toBeInTheDocument();
    expect(within(answer).getByText(/45 tokens \(18 in \/ 27 out\)/)).toBeInTheDocument();
  });

  it("renders the route from the response headers, including the group resolution", async () => {
    // The thing no other playground shows: not just the answer, but which name became which.
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));

    const flow = await screen.findByTestId("playground-flow");
    expect(within(flow).getByText("Resolve")).toBeInTheDocument();
    expect(within(flow).getByText(/chat-balanced -> gpt-4o-mini/)).toBeInTheDocument();
    expect(within(flow).getByText("Provider served")).toBeInTheDocument();
    // No fallback header was sent, so no fallback stage - absence is "no evidence", not "no".
    expect(within(flow).queryByText("Fallback")).toBeNull();
    expect(within(flow).getByText(/backed by a response header the gateway actually sent/i))
      .toBeInTheDocument();
  });
});
