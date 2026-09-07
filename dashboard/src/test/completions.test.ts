/**
 * The /v1 payoff client (the ONE deliberate non-api<T>() fetch) + flow
 * reconstruction — ruling B1: every rendered stage is backed by a real value
 * from THAT response; a header the gateway didn't send = a stage that doesn't
 * exist. Null body usage = no token/cost line, never a faked $0.
 *
 * Mutations:
 *  · M-STAGE (no-invented-stage): in reconstructFlow, push the Cache stage
 *    unconditionally (even when X-Cache is absent) → "invents nothing" reddens.
 *  · M-COST: render a "$0" fallback when usage is null → the null-usage test
 *    reddens (asserts no "$" and no token text).
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { sendCompletion, reconstructFlow, type CompletionResult } from "@/lib/completions";

const fetchMock = vi.fn();
beforeEach(() => vi.stubGlobal("fetch", fetchMock));
afterEach(() => { fetchMock.mockReset(); vi.unstubAllGlobals(); });

function v1Response(body: unknown, headers: Record<string, string>, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

const FULL_HEADERS = {
  "X-Requested-Model": "gpt-4o",
  "X-Resolved-Model": "gpt-4o",
  "X-Model-Resolution": "exact",
  "X-Served-Provider": "openai",
  "X-Route-Mode": "pipeline",
  "X-Cache": "miss",
  "X-Trace-Id": "0af7651916cd43dd8448eb211c80319c",
  "X-Request-ID": "req-123",
};

describe("sendCompletion", () => {
  it("fires the REAL /v1/chat/completions with the Bearer key and the picked model", async () => {
    fetchMock.mockResolvedValueOnce(v1Response(
      { model: "gpt-4o", choices: [{ message: { content: "Hi!" } }], usage: null },
      FULL_HEADERS));
    await sendCompletion("sk-pointsman-RAW", "gpt-4o", "hello");

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/v1/chat/completions");
    expect(init.method).toBe("POST");
    expect((init.headers as Record<string, string>).Authorization).toBe("Bearer sk-pointsman-RAW");
    const body = JSON.parse(init.body as string);
    expect(body.model).toBe("gpt-4o");
    expect(body.messages).toEqual([{ role: "user", content: "hello" }]);
  });

  it("a real denial surfaces honestly: error envelope message + status, headers still parsed", async () => {
    fetchMock.mockResolvedValueOnce(v1Response(
      { error: { message: "Model not allowed for this key.", type: "forbidden_error" } },
      { "X-Requested-Model": "gpt-4o", "X-Request-ID": "req-9" }, 403));
    const r = await sendCompletion("sk-pointsman-RAW", "gpt-4o", "hello");
    expect(r.ok).toBe(false);
    expect(r.status).toBe(403);
    expect(r.content).toBe("Model not allowed for this key.");
    expect(r.errorType).toBe("forbidden_error");
    expect(r.headers.requestedModel).toBe("gpt-4o");
  });
});

describe("reconstructFlow - stages only from real values (B1)", () => {
  function result(headers: Record<string, string>, usage: CompletionResult["usage"] = null,
    servedModel: string | null = null): CompletionResult {
    const h = new Headers(headers);
    return {
      ok: true, status: 200, content: "x", errorType: null,
      headers: {
        requestedModel: h.get("X-Requested-Model"),
        resolvedModel: h.get("X-Resolved-Model"),
        providerModel: h.get("X-Provider-Model"),
        cacheSemantic: h.get("X-Cache-Semantic"),
        cacheThreshold: h.get("X-Cache-Threshold"),
        decisionId: h.get("X-Decision-Id"),
        degraded: h.get("X-Degraded"),
        guardrailResult: h.get("X-Guardrail-Result"),
        rateLimitScope: h.get("X-RateLimit-Scope"),
        rateLimitDimension: h.get("X-RateLimit-Dimension"),
        semanticGroup: h.get("X-Semantic-Group"),
        missingCapability: h.get("X-Missing-Capability"),
        modelResolution: h.get("X-Model-Resolution"),
        servedProvider: h.get("X-Served-Provider"),
        attemptedModels: h.get("X-Attempted-Models")?.split(",").map((s) => s.trim()) ?? null,
        routeMode: h.get("X-Route-Mode"),
        cache: h.get("X-Cache"),
        cacheSimilarity: h.get("X-Cache-Similarity"),
        rateLimitRequests: null, rateLimitTokens: null, guardrails: null,
        traceId: h.get("X-Trace-Id"), requestId: h.get("X-Request-ID"),
      },
      usage, servedModel,
    };
  }

  it("full headers -> resolve, cache, route, result - in pipeline order", () => {
    const flow = reconstructFlow(result(FULL_HEADERS, null, "gpt-4o"));
    expect(flow.map((s) => s.key)).toEqual(["resolve", "cache", "route", "result"]);
    expect(flow.find((s) => s.key === "route")!.detail).toContain("openai");
  });

  it("invents NOTHING: a header the gateway didn't send is a stage that doesn't exist", () => {
    // only resolution headers — no cache, no provider, no attempts
    const flow = reconstructFlow(result({ "X-Requested-Model": "gpt-4o", "X-Resolved-Model": "gpt-4o" }));
    expect(flow.map((s) => s.key)).toEqual(["resolve"]);
    // and a completely header-less response (network edge) renders zero stages
    expect(reconstructFlow(result({}))).toEqual([]);
  });

  /**
   * b4832bc disclosed the provider's own model claim on X-Provider-Model, never in the body. The
   * header's absence is deliberately NOT a claim that nothing was rewritten - it is absent on
   * cache hits, streams and error paths too, so a missing header must stay silent rather than
   * render as agreement.
   */
  it("provider-model: a stage appears when the provider served a name we did not resolve to", () => {
    const flow = reconstructFlow(result({
      "X-Requested-Model": "gpt-4o",
      "X-Resolved-Model": "gpt-4o",
      "X-Provider-Model": "gpt-4o-2026-08-01",
    }));
    expect(flow.find((st) => st.key === "provider-model")?.detail).toBe("gpt-4o-2026-08-01");
  });

  it("provider-model: silent when the provider served exactly what we resolved to", () => {
    const flow = reconstructFlow(result({
      "X-Resolved-Model": "gpt-4o", "X-Provider-Model": "gpt-4o",
    }));
    expect(flow.find((st) => st.key === "provider-model")).toBeUndefined();
  });

  it("provider-model: silent when the header is absent, which is not agreement", () => {
    const flow = reconstructFlow(result({ "X-Resolved-Model": "gpt-4o", "X-Cache": "HIT" }));
    expect(flow.find((st) => st.key === "provider-model")).toBeUndefined();
  });


  it("the fallback stage appears ONLY when the request actually laddered (>1 attempted)", () => {
    const laddered = reconstructFlow(result({
      ...FULL_HEADERS, "X-Attempted-Models": "gpt-4o, claude-sonnet-5",
    }, null, "claude-sonnet-5"));
    expect(laddered.find((s) => s.key === "attempts")!.detail).toBe("gpt-4o -> claude-sonnet-5");

    const single = reconstructFlow(result({ ...FULL_HEADERS, "X-Attempted-Models": "gpt-4o" }));
    expect(single.find((s) => s.key === "attempts")).toBeUndefined();
  });

  it("NULL usage -> the result stage has no token/cost text, and no stage anywhere says '$'", () => {
    const flow = reconstructFlow(result(FULL_HEADERS, null, "gpt-4o"));
    const rendered = flow.map((s) => `${s.label} ${s.detail}`).join(" | ");
    expect(rendered).not.toContain("$");
    expect(rendered).not.toContain("token");
    expect(flow.find((s) => s.key === "result")!.detail).toBe("gpt-4o");
  });

  it("usage present -> the result stage carries the real token counts (still no invented $)", () => {
    const flow = reconstructFlow(result(FULL_HEADERS,
      { prompt_tokens: 12, completion_tokens: 30, total_tokens: 42 }, "gpt-4o"));
    const detail = flow.find((s) => s.key === "result")!.detail;
    expect(detail).toContain("42 tokens");
    expect(detail).toContain("12 in / 30 out");
    expect(detail).not.toContain("$");
  });
});

