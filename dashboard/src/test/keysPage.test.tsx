/**
 * Keys page + the ONCE-ONLY security property (the load-bearing one, ruling A3):
 *  · create → the raw key appears in the reveal, held only in React state;
 *  · it is NEVER persisted — localStorage, sessionStorage, and cookies stay
 *    clean of it;
 *  · it is sent to NO endpoint except the real /v1 test call — every other
 *    fetch this page makes is scanned for the raw key;
 *  · after "I've stored it", the list renders ONLY key_prefix — the raw key is
 *    gone from the DOM and unrecoverable;
 *  · the payoff fires the real /v1 call with the key and renders the flow from
 *    real headers; null usage → no "$" anywhere.
 *
 * Mutations:
 *  · M-PERSIST: localStorage.setItem("last-key", issued.key) in KeyReveal →
 *    the storage-stays-clean assertion reddens.
 *  · M-REDISPLAY: render `k.key` (or echo issued.key into the list row) →
 *    the raw-key-gone-after-reveal assertion reddens.
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import Keys from "@/pages/connect/Keys";
import { SendFirstRequest } from "@/pages/connect/SendFirstRequest";

const RAW_KEY = "pointsman_test_ab12cd34_THE-RAW-KEY-shown-once-only";

vi.mock("@/auth/AuthContext", () => ({
  useAuth: () => ({
    status: "authenticated",
    me: { accountId: "a1", username: "tenant", role: "TENANT_ADMIN", orgId: "org1", workspaces: [] },
  }),
}));

const fetchMock = vi.fn();
let completionResponse: Response;

function json(status: number, body: unknown, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status, headers: { "Content-Type": "application/json", ...headers },
  });
}

const KEY_ROW = {
  id: "k1", key_prefix: "pointsman_test_ab12cd34", label: "prod-bot", kind: "SERVICE",
  allowed_models: ["gpt-4o-mini"], budget_usd: 25, rate_limit_rpm: 60,
  rate_limit_tpm: 100000, expires_at: null, created_at: "2026-07-10T00:00:00Z",
};
const MODEL_ROW = {
  id: "m1", provider_name: "openai", model_id: "gpt-4o-mini", aliases: null,
  input_per1k: 0.00015, output_per1k: 0.0006, context_window: 128000, max_output: 16384,
  capabilities: null, fallback_model: null, enabled: true,
  deprecated_at: null, tags: null, lifecycle: "ACTIVE",
};

/** Stub the page's world: models list, keys list, create; everything recorded. */
function stubKeysWorld(rows: unknown[] = [KEY_ROW]) {
  fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
    const method = (init.method ?? "GET").toUpperCase();
    if (url.includes("/catalog/page")) return Promise.resolve(json(200, { items: ["gpt-4o-mini", "llama3.2", "gpt-4o"].map(id => ({ id, object: "model" })), total: 3 }));
    if (url.includes("/catalog/entry")) return Promise.resolve(json(200, { id: new URL(url, "http://local").searchParams.get("id"), object: "model" }));
    if (url.includes("/catalog/lookup")) return Promise.resolve(json(200,JSON.parse(init.body as string).map((id:string)=>({id,object:"model"}))));
    if (url === "/v1/chat/completions") return Promise.resolve(completionResponse);
    if (url.endsWith("/admin/registry/models")) return Promise.resolve(json(200, [MODEL_ROW]));
    if (url.includes("/admin/organizations/org1/keys") && method === "GET")
      return Promise.resolve(json(200, { items: rows, total: rows.length, page: 0, size: 25, unclassified_total: rows.filter(k => (k as { kind: string }).kind === "UNCLASSIFIED").length }));   // Slice 1a: paginated envelope (+?size=100)
    if (url.endsWith("/admin/organizations/org1/keys") && method === "POST")
      return Promise.resolve(json(201, { ...KEY_ROW, id: "k2", key: RAW_KEY, key_prefix: "pointsman_test_cd34ef56", label: null, allowed_models: [] }));
    if (url.endsWith("/rotate") && method === "POST")
      return Promise.resolve(json(201, { ...KEY_ROW, key: RAW_KEY, key_prefix: "pointsman_test_ab12cd34" }));
    return Promise.resolve(json(200, {}));
  });
}

function renderKeys() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}><MemoryRouter><Keys /></MemoryRouter></QueryClientProvider>
  );
}

beforeEach(() => {
  stubKeysWorld();
  vi.stubGlobal("fetch", fetchMock);
  document.cookie = "XSRF-TOKEN=tok; path=/";
  localStorage.clear();
  sessionStorage.clear();
});
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

/** Every fetch this page made, serialized — to prove where the raw key did NOT go. */
function allCallsSerialized(): { url: string; text: string }[] {
  return fetchMock.mock.calls.map(([url, init]) => ({
    url: String(url),
    text: JSON.stringify({ url, headers: (init as RequestInit)?.headers, body: (init as RequestInit)?.body }),
  }));
}

describe("the list renders only key_prefix (the raw key does not exist here)", () => {
  it("shows prefix, label, model chips, budget, limits", async () => {
    stubKeysWorld();
    renderKeys();
    expect(await screen.findByText("pointsman_test_ab12cd34...")).toBeInTheDocument();
    expect(screen.getByText("prod-bot")).toBeInTheDocument();
    expect(screen.getByText("gpt-4o-mini")).toBeInTheDocument();
    expect(screen.getByText("$25")).toBeInTheDocument();
    expect(screen.queryByText(RAW_KEY)).not.toBeInTheDocument();
  });

  it("empty allow-list renders the 'no key-level limit' chip - the row states what it knows, never a runtime claim", async () => {
    stubKeysWorld([{ ...KEY_ROW, allowed_models: [] }]);
    renderKeys();
    expect(await screen.findByText("no key-level limit")).toBeInTheDocument();
  });
});

describe("ONCE-ONLY (A3): create -> reveal -> gone", () => {
  it("the raw key appears exactly in the reveal, is never persisted, goes to no admin endpoint, and vanishes after 'I've stored it'", async () => {
    stubKeysWorld([]);
    renderKeys();
    const user = userEvent.setup();

    // create — header + empty-state both offer the button. V34 pin (M-KIND-PRESELECTED):
    // the form preselects NO kind and submit stays disabled until the creator declares one -
    // preselect either kind (or drop the gate) and this reddens.
    await user.click((await screen.findAllByRole("button", { name: /create a key/i }))[0]);
    const submit = await screen.findByRole("button", { name: /^create key$/i });
    expect(submit).toBeDisabled();
    await user.click(screen.getByRole("button", { name: /^Personal/ }));
    await user.click(submit);

    // …and the body carries the declared kind (the server refuses without it)
    const createCall = fetchMock.mock.calls.find((c) =>
      String(c[0]).includes("/keys") && (c[1] as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((createCall![1] as RequestInit).body as string).kind).toBe("personal");

    // 1 — the reveal MOMENT: the raw key is visible, with the warning + curl
    const reveal = await screen.findByTestId("raw-key");
    expect(reveal).toHaveTextContent(RAW_KEY);
    expect(screen.getByText(/store it now/i)).toBeInTheDocument();
    expect(screen.getByText(new RegExp(`Bearer ${RAW_KEY}`))).toBeInTheDocument(); // the curl

    // 2 — NEVER persisted: no storage, no cookie carries it
    expect(localStorage.length).toBe(0);
    expect(sessionStorage.length).toBe(0);
    expect(document.cookie).not.toContain(RAW_KEY);

    // 3 — sent to NO endpoint: scan every fetch this page made (create's RESPONSE
    //     carried it; no REQUEST may). /v1 is the only permitted destination and
    //     none was fired here.
    for (const call of allCallsSerialized()) {
      expect(call.text).not.toContain(RAW_KEY);
    }

    // 4 — after "I've stored it": back to the page, the raw key is GONE from the DOM
    await user.click(screen.getByRole("button", { name: /i've stored it/i }));
    await waitFor(() => expect(screen.queryByTestId("raw-key")).not.toBeInTheDocument());
    expect(screen.queryByText(RAW_KEY)).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain(RAW_KEY);
  });

  it("rotate lands in the same once-only reveal with the NEW raw key", async () => {
    stubKeysWorld();
    renderKeys();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: /rotate/i }));
    expect(await screen.findByTestId("raw-key")).toHaveTextContent(RAW_KEY);
    expect(localStorage.length).toBe(0);
    expect(sessionStorage.length).toBe(0);
  });
});

describe("the payoff (SendFirstRequest) fires the REAL /v1 call and renders only real stages", () => {
  function renderPayoff(props: Partial<React.ComponentProps<typeof SendFirstRequest>> = {}) {
    return render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}><SendFirstRequest rawKey={RAW_KEY} allowedModels={["gpt-4o-mini"]} modelOptions={[]} {...props} /></QueryClientProvider>
    );
  }

  it("sends Bearer <raw key> to /v1/chat/completions ONLY, and the flow comes from the real headers", async () => {
    completionResponse = json(200,
      { model: "gpt-4o-mini", choices: [{ message: { content: "A gateway routes LLM traffic." } }], usage: { prompt_tokens: 12, completion_tokens: 9, total_tokens: 21 } },
      {
        "X-Requested-Model": "gpt-4o-mini", "X-Resolved-Model": "gpt-4o-mini",
        "X-Served-Provider": "openai", "X-Route-Mode": "pipeline", "X-Cache": "miss",
        "X-Trace-Id": "0af7651916cd43dd8448eb211c80319c",
      });
    renderPayoff();
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: /send request/i }));

    // the ONE fetch: /v1 with the Bearer key
    const completions = fetchMock.mock.calls.filter(([url]) => url === "/v1/chat/completions");
    expect(completions).toHaveLength(1);
    const [url, init] = completions[0];
    expect(fetchMock.mock.calls.every(([url]) => !String(url).includes(RAW_KEY))).toBe(true);
    expect(url).toBe("/v1/chat/completions");
    expect((init.headers as Record<string, string>).Authorization).toBe(`Bearer ${RAW_KEY}`);

    // the real response + header-backed stages
    expect(await screen.findByText("A gateway routes LLM traffic.")).toBeInTheDocument();
    expect(screen.getByText("Resolve")).toBeInTheDocument();
    expect(screen.getByText("Cache")).toBeInTheDocument();
    expect(screen.getByText("Route")).toBeInTheDocument();
    expect(screen.getByText("Result")).toBeInTheDocument();
    // no ladder header → no Fallback stage invented
    expect(screen.queryByText("Fallback")).not.toBeInTheDocument();
    // celebration
    expect(screen.getByText(/first request through the gateway/i)).toBeInTheDocument();
  });

  it("NULL usage -> the flow renders WITHOUT any cost - no '$' anywhere, and the honest note shows", async () => {
    completionResponse = json(200,
      { model: "llama3.2", choices: [{ message: { content: "Hello." } }], usage: null },
      { "X-Requested-Model": "llama3.2", "X-Resolved-Model": "llama3.2", "X-Served-Provider": "ollama" });
    renderPayoff({ allowedModels: ["llama3.2"] });
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: /send request/i }));

    expect(await screen.findByText("Hello.")).toBeInTheDocument();
    expect(screen.getByText(/no token usage/i)).toBeInTheDocument();
    expect(document.body.textContent).not.toContain("$");
  });

  it("a REAL denial shows honestly (the key's scope in action), no celebration", async () => {
    completionResponse = json(403,
      { error: { message: "Model not allowed for this key.", type: "forbidden_error" } },
      { "X-Requested-Model": "gpt-4o" });
    renderPayoff({ allowedModels: ["gpt-4o"] });
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: /send request/i }));

    expect(await screen.findByText("Model not allowed for this key.")).toBeInTheDocument();
    expect(screen.getByText(/your key's real scope/i)).toBeInTheDocument();
    expect(screen.queryByText(/first request through the gateway/i)).not.toBeInTheDocument();
  });

  it("standalone entry (no rawKey) asks for a paste - we genuinely can't recover the key", () => {
    renderPayoff({ rawKey: undefined });
    expect(screen.getByLabelText(/your api key/i)).toBeInTheDocument();
    expect(screen.getByText(/we never stored it/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /send request/i })).toBeDisabled();
  });
});

it("can browse beyond the old 100-key cutoff and filter on the server", async () => {
  stubKeysWorld();
  const original = fetchMock.getMockImplementation()!;
  fetchMock.mockImplementation((url: string, init: RequestInit = {}) => {
    if (url.includes("/keys/browse")) {
      const params = new URL(url, "http://localhost").searchParams;
      const page = Number(params.get("page"));
      const search = params.get("search") ?? "";
      return Promise.resolve(json(200, { items: [{ ...KEY_ROW, label: search ? "match-199" : `key-page-${page}` }],
        total: search ? 1 : 200, page, size: 25, unclassified_total: 120 }));
    }
    return original(url, init);
  });
  renderKeys();
  await screen.findByText("key-page-0");
  expect(screen.getByTestId("unclassified-bar")).toHaveTextContent("120 keys are unclassified");
  const user = userEvent.setup();
  for (let page = 1; page <= 4; page++) {
    await user.click(screen.getByRole("button", { name: "Next API keys page" }));
    await screen.findByText(`key-page-${page}`);
  }
  await user.type(screen.getByRole("searchbox", { name: "Search API keys" }), "match-199");
  await screen.findByText("match-199");
  expect(fetchMock.mock.calls.some(([url]) => String(url).includes("page=0&size=25&search=match-199"))).toBe(true);
  expect(screen.getByTestId("unclassified-bar")).toHaveTextContent("120 keys are unclassified");
});
