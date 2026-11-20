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

let COMPLETION_HEADERS: Record<string, string> = {};
const BASE_HEADERS: Record<string, string> = {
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
  COMPLETION_HEADERS = { ...BASE_HEADERS };
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    calls.push({ url, init });
    if (url.startsWith("/v1/catalog/page")) {
      return { ok: true, json: async () => ({ items: CATALOG.data, total: CATALOG.data.length }) } as Response;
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
    const keyed = calls.filter((c) => c.url.startsWith("/v1/catalog/page") && c.init?.headers);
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
  it("does not load an unrestricted catalog or send before the caller applies a key and explicitly sends", async () => {
    renderPage();
    expect(calls.some(c => c.url.startsWith("/v1"))).toBe(false);
    await userEvent.type(screen.getByLabelText("API key"), "sk-sample-only");
    expect(calls.some(c => c.url.startsWith("/v1"))).toBe(false);
    await userEvent.click(screen.getByTestId("playground-use-key"));
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    expect(calls.filter(c => c.url === "/v1/chat/completions")).toHaveLength(0);
    expect(calls.every(c => c.url.startsWith("/v1/catalog/"))).toBe(true);
  });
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

describe("the levers are the gateway's own, and they reach the wire", () => {
  const sendWith = async (testid: string, value: string) => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.selectOptions(screen.getByTestId(testid), value);
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    return (calls.find((c) => c.url === "/v1/chat/completions")!
      .init!.headers as Record<string, string>);
  };

  it("sends the task type, which is what keys the bandit's belief", async () => {
    expect(await sendWith("lever-taskType", "code")).toMatchObject({ "X-Task-Type": "code" });
  });

  it("sends consistency mode, the lever that stops the ladder substituting", async () => {
    expect(await sendWith("lever-routeMode", "consistency"))
      .toMatchObject({ "X-Route-Mode": "consistency" });
  });

  it("sends the cache bypass", async () => {
    expect(await sendWith("lever-cacheControl", "no-store"))
      .toMatchObject({ "X-Cache-Control": "no-store" });
  });

  it("omits a lever left unset, because these vocabularies are closed", async () => {
    // A blank X-Task-Type is a 400, not a default - so an untouched control must send nothing.
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    const sent = calls.find((c) => c.url === "/v1/chat/completions")!
      .init!.headers as Record<string, string>;
    expect(sent).not.toHaveProperty("X-Task-Type");
    expect(sent).not.toHaveProperty("X-Route-Mode");
  });

  it("keeps X-Route-Mode and X-Routing-Mode apart, which differ by one character by ruling", async () => {
    const sent = await sendWith("lever-tier", "quality");
    expect(sent["X-Routing-Mode"]).toBe("quality");
    expect(sent["X-Route-Mode"]).toBeUndefined();
  });

  /*
   * The last two levers were typed on RequestLevers and reachable by sendCompletion, and the page
   * offered no control for either - so the client could send them and no user could. They are not
   * closed vocabularies, which is why they were skipped when the rest were built as selects, and
   * why they need their own shapes here: free text and a flag.
   */
  it("sends a caller-chosen session id, which is free text rather than a vocabulary", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.type(screen.getByTestId("lever-sessionId"), "demo-thread-1");
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    const sent = calls.find((c) => c.url === "/v1/chat/completions")!
      .init!.headers as Record<string, string>;
    expect(sent["X-Session-Id"]).toBe("demo-thread-1");
  });

  it("sends the reasoning flag only when ticked, and as the literal the gateway reads", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByTestId("lever-includeReasoning"));
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    const sent = calls.find((c) => c.url === "/v1/chat/completions")!
      .init!.headers as Record<string, string>;
    expect(sent["X-Include-Reasoning"]).toBe("true");
  });

  it("omits both when untouched - an empty session id is not a session", async () => {
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    const sent = calls.find((c) => c.url === "/v1/chat/completions")!
      .init!.headers as Record<string, string>;
    expect(sent).not.toHaveProperty("X-Session-Id");
    expect(sent).not.toHaveProperty("X-Include-Reasoning");
  });
});

describe("it surfaces what the gateway disclosed, not just the answer", () => {
  it("renders the decision id, guardrail verdict and remaining headroom", async () => {
    Object.assign(COMPLETION_HEADERS, {
      "X-Decision-Id": "d-abc123",
      "X-Guardrail-Result": "passed - 3 rules ran",
      "X-RateLimit-Remaining-Requests": "238",
      "X-RateLimit-Scope": "organization",
    });
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));

    const panel = await screen.findByTestId("playground-disclosures");
    expect(within(panel).getByText("d-abc123")).toBeInTheDocument();
    expect(within(panel).getByText(/passed - 3 rules ran/)).toBeInTheDocument();
    expect(within(panel).getByText(/238 requests/)).toBeInTheDocument();
    expect(within(panel).getByText(/on the organization limit/i)).toBeInTheDocument();
    // The decision id is only useful if you know where to take it.
    expect(within(panel).getByText(/Observe > Learning/)).toBeInTheDocument();
  });

  it("says an exact cache match is exact, and a semantic one is semantic with its margin", async () => {
    Object.assign(COMPLETION_HEADERS, {
      "X-Cache": "HIT", "X-Cache-Semantic": "true",
      "X-Cache-Similarity": "0.964", "X-Cache-Threshold": "0.920",
    });
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));

    const panel = await screen.findByTestId("playground-disclosures");
    expect(within(panel).getByText(/answered from cache \(semantic match\)/i)).toBeInTheDocument();
    expect(within(panel).getByText(/cosine 0.964, needed 0.920/)).toBeInTheDocument();
  });

  it("renders no disclosure row for a header the gateway did not send", async () => {
    // Absence is missing evidence, never a zero - the same rule the route stages follow.
    for (const k of Object.keys(COMPLETION_HEADERS)) delete COMPLETION_HEADERS[k];
    COMPLETION_HEADERS["X-Resolved-Model"] = "gpt-4o-mini";
    await withKey();
    await screen.findByRole("option", { name: /gpt-4o-mini/ });
    await userEvent.click(screen.getByRole("button", { name: /^Send$/ }));
    await screen.findByTestId("playground-answer");
    expect(screen.queryByTestId("playground-disclosures")).toBeNull();
  });
});
