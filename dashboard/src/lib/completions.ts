/**
 * The ONE deliberate exception to "everything through api<T>()": the payoff fires a REAL
 * data-plane /v1/chat/completions with the user's raw Bearer key (ruling A3). Same-origin
 * (the /v1 proxy), so a plain fetch — no session, no CSRF, no api<T>() wrapper.
 *
 * The trace flow is RECONSTRUCTED from the real response headers/body (ruling B1) — never
 * invented. A stage renders only when THIS request emitted a backing value. Cost/tokens come
 * from the body's `usage`, which MAY BE NULL (Ollama and other providers omit it); when null,
 * the flow shows no cost/token stage — never a faked $0.
 */

export interface CompletionResult {
  ok: boolean;
  status: number;
  /** The assistant text, or the error envelope's message on a non-2xx. */
  content: string | null;
  errorType: string | null;
  /** Parsed real headers (only the ones this request actually set). */
  headers: CompletionHeaders;
  /** Body usage — null when the provider omitted it. */
  usage: Usage | null;
  /** The served model from the body (authoritative), or null. */
  servedModel: string | null;
}

export interface Usage {
  prompt_tokens: number;
  completion_tokens: number;
  total_tokens: number;
}

export interface CompletionHeaders {
  requestedModel: string | null;
  resolvedModel: string | null;
  /**
   * b4832bc: the provider's OWN model claim, disclosed on a header and deliberately NOT in the
   * body (the body keeps the alias the caller asked for, so an OpenAI-compatible client sees what
   * it expects). It differs from resolvedModel when an alias points at a dated snapshot - asking
   * for "gpt-4o" and being served "gpt-4o-2026-08-01" is the case worth seeing.
   *
   * <p>The header is absent on cache hits, streamed responses and error paths, because there is no
   * honest value before the provider has spoken. Absence is therefore NOT agreement, and the trace
   * shows this stage only when the header is present AND actually differs.
   */
  providerModel: string | null;
  modelResolution: string | null;   // "exact" | "alias …" | "fallback …" etc.
  servedProvider: string | null;
  attemptedModels: string[] | null; // the fallback ladder path, if it laddered
  routeMode: string | null;
  cache: string | null;             // "hit" | "miss"
  cacheSimilarity: string | null;
  /** X-Cache-Semantic: the semantic tier answered rather than the exact one. */
  cacheSemantic: string | null;
  /** X-Cache-Threshold: the cosine floor this match had to clear. */
  cacheThreshold: string | null;
  /** X-Decision-Id: the routing decision - the join key into Observe > Learning. */
  decisionId: string | null;
  /** X-Degraded: a component failed open and the request was served anyway. */
  degraded: string | null;
  /** X-Guardrail-Result: what the guardrail chain decided. */
  guardrailResult: string | null;
  /** X-RateLimit-Scope / -Dimension: WHICH limit the remaining counts belong to. */
  rateLimitScope: string | null;
  rateLimitDimension: string | null;
  /** X-Semantic-Group: a blank-model request routed by description embedding. */
  semanticGroup: string | null;
  /** X-Missing-Capability: why a capability filter refused. */
  missingCapability: string | null;
  rateLimitRequests: string | null;
  rateLimitTokens: string | null;
  guardrails: string | null;
  traceId: string | null;
  requestId: string | null;
  /** Gateway UUID used on ledger rows; distinct from X-Request-ID and numeric ledger ID. */
  gatewayRequestId?: string | null;
}

function parseHeaders(h: Headers): CompletionHeaders {
  const attempted = h.get("X-Attempted-Models");
  return {
    requestedModel: h.get("X-Requested-Model"),
    resolvedModel: h.get("X-Resolved-Model"),
    providerModel: h.get("X-Provider-Model"),
    modelResolution: h.get("X-Model-Resolution"),
    servedProvider: h.get("X-Served-Provider"),
    attemptedModels: attempted ? attempted.split(",").map((s) => s.trim()).filter(Boolean) : null,
    routeMode: h.get("X-Route-Mode") ?? h.get("X-Routing-Mode"),
    cache: h.get("X-Cache"),
    cacheSimilarity: h.get("X-Cache-Similarity"),
    cacheSemantic: h.get("X-Cache-Semantic"),
    cacheThreshold: h.get("X-Cache-Threshold"),
    decisionId: h.get("X-Decision-Id"),
    degraded: h.get("X-Degraded"),
    guardrailResult: h.get("X-Guardrail-Result"),
    rateLimitScope: h.get("X-RateLimit-Scope"),
    rateLimitDimension: h.get("X-RateLimit-Dimension"),
    semanticGroup: h.get("X-Semantic-Group"),
    missingCapability: h.get("X-Missing-Capability"),
    rateLimitRequests: h.get("X-RateLimit-Remaining-Requests"),
    rateLimitTokens: h.get("X-RateLimit-Remaining-Tokens"),
    guardrails: h.get("X-Guardrails"),
    traceId: h.get("X-Trace-Id"),
    requestId: h.get("X-Request-ID"),
    gatewayRequestId: h.get("X-Pointsman-Request-ID"),
  };
}

/** Fire the real request. The raw key is used here and NOWHERE else — never stored. */
/**
 * The caller-side levers the gateway actually reads, transcribed from
 * {@code ChatCompletionsController.chatCompletions}'s header parameters and the enums behind them.
 * Every value here is a real one - the closed vocabularies 400 on a typo, so an invented value
 * would fail loudly rather than be ignored.
 */
export interface RequestLevers {
  /** X-Task-Type. CLOSED: code|summarize|extract|chat|reasoning. Keys the bandit's posterior. */
  taskType?: string;
  /** X-Route-Mode: availability (default) | consistency. Binds the ladder. */
  routeMode?: string;
  /** X-Route-Preference: fastest | cheapest | balanced. An ordering, never an exclusion. */
  routePreference?: string;
  /** X-Routing-Mode: cost | balanced | quality. The blank-model tier. NOT X-Route-Mode. */
  tier?: string;
  /** X-Cache-Control: no-cache (recompute, still write) | no-store (bypass entirely). */
  cacheControl?: string;
  /** X-Session-Id. Groups calls for session limits; caller-declared, never a boundary. */
  sessionId?: string;
  /** X-Include-Reasoning. */
  includeReasoning?: boolean;
  stream?: boolean;
}

export async function sendCompletion(
  rawKey: string,
  model: string,
  prompt: string,
  levers: RequestLevers = {}
): Promise<CompletionResult> {
  const requestHeaders: Record<string, string> = {
    "Content-Type": "application/json",
    Authorization: `Bearer ${rawKey}`,
  };
  // Only send a header the caller actually set: an empty header is not the same as an absent one,
  // and these vocabularies are closed - a blank value would be a 400 rather than a default.
  if (levers.taskType) requestHeaders["X-Task-Type"] = levers.taskType;
  if (levers.routeMode) requestHeaders["X-Route-Mode"] = levers.routeMode;
  if (levers.routePreference) requestHeaders["X-Route-Preference"] = levers.routePreference;
  if (levers.tier) requestHeaders["X-Routing-Mode"] = levers.tier;
  if (levers.cacheControl) requestHeaders["X-Cache-Control"] = levers.cacheControl;
  if (levers.sessionId) requestHeaders["X-Session-Id"] = levers.sessionId;
  if (levers.includeReasoning) requestHeaders["X-Include-Reasoning"] = "true";

  const res = await fetch("/v1/chat/completions", {
    method: "POST",
    headers: requestHeaders,
    body: JSON.stringify({
      model,
      messages: [{ role: "user", content: prompt }],
      max_tokens: 256,
    }),
  });

  const headers = parseHeaders(res.headers);
  const payload = await res.json().catch(() => null);

  if (!res.ok) {
    return {
      ok: false,
      status: res.status,
      content: payload?.error?.message ?? `Request failed (${res.status})`,
      errorType: payload?.error?.type ?? null,
      headers,
      usage: null,
      servedModel: headers.resolvedModel,
    };
  }

  const usage: Usage | null = payload?.usage ?? null;
  const content: string | null = payload?.choices?.[0]?.message?.content ?? null;
  return {
    ok: true,
    status: res.status,
    content,
    errorType: null,
    headers,
    usage,
    servedModel: payload?.model ?? headers.resolvedModel,
  };
}

/* ── flow reconstruction (only real-backed stages) ─────────────────────────── */

export type FlowStageKey = "resolve" | "cache" | "route" | "provider-model" | "attempts" | "result";

export interface FlowStage {
  key: FlowStageKey;
  label: string;
  /** The real value(s) backing this stage — always present (stage is dropped otherwise). */
  detail: string;
  hue: "sky" | "aqua" | "iris" | "violet" | "mint";
}

/**
 * Builds the stage list from real values only. A stage with no backing header/body value is
 * simply absent — the flow never shows an empty or invented step.
 */
export function reconstructFlow(r: CompletionResult): FlowStage[] {
  const h = r.headers;
  const stages: FlowStage[] = [];

  if (h.requestedModel || h.resolvedModel) {
    const from = h.requestedModel ?? "?";
    const to = h.resolvedModel ?? from;
    const detail = from === to ? to : `${from} -> ${to}`;
    stages.push({
      key: "resolve", label: "Resolve", hue: "sky",
      detail: h.modelResolution && h.modelResolution !== "exact" ? `${detail} | ${h.modelResolution}` : detail,
    });
  }

  if (h.cache) {
    const sim = h.cacheSimilarity ? ` | cosine ${h.cacheSimilarity}` : "";
    stages.push({ key: "cache", label: "Cache", hue: "aqua", detail: `${h.cache}${sim}` });
  }

  if (h.servedProvider || h.routeMode) {
    const mode = h.routeMode ? ` | ${h.routeMode}` : "";
    stages.push({
      key: "route", label: "Route", hue: "iris",
      detail: `${h.servedProvider ?? "provider"}${mode}`,
    });
  }

  // The provider served something other than the name we resolved to - an alias resolving to a
  // dated snapshot, most often. Shown only on a real difference: repeating the same string as a
  // separate stage would be noise, and absence of the header is not a claim that they matched.
  if (h.providerModel && h.providerModel !== h.resolvedModel) {
    stages.push({
      key: "provider-model", label: "Provider served", hue: "iris",
      detail: h.providerModel,
    });
  }

  // Only when the request actually laddered (more than one model attempted).
  if (h.attemptedModels && h.attemptedModels.length > 1) {
    stages.push({
      key: "attempts", label: "Fallback", hue: "violet",
      detail: h.attemptedModels.join(" -> "),
    });
  }

  // Result: served model + tokens IF usage present. Cost is not emitted by the gateway
  // (no header, and body usage carries only token counts) — so we show tokens, never a $.
  if (r.servedModel || r.usage) {
    let detail = r.servedModel ?? "complete";
    if (r.usage) {
      detail += ` | ${r.usage.total_tokens} tokens (${r.usage.prompt_tokens} in / ${r.usage.completion_tokens} out)`;
    }
    stages.push({ key: "result", label: "Result", hue: "mint", detail });
  }

  return stages;
}
