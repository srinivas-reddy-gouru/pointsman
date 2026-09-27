import { PageTitle } from "@/components/workspace/PageTitle";
import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { CornerDownLeft, Play, TriangleAlert } from "lucide-react";
import { cn } from "@/lib/utils";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import { fetchCatalog, isAlias, sortForDisplay } from "@/lib/catalog";
import { ms } from "@/lib/format";
import {
  reconstructFlow, sendCompletion,
  type CompletionResult, type FlowStage, type RequestLevers,
} from "@/lib/completions";

/**
 * The levers the gateway actually reads, from ChatCompletionsController's header parameters.
 * Every vocabulary here is CLOSED server-side - a typo is a 400, not a silent default - so these
 * are select boxes rather than free text, and each carries what it is FOR rather than its name.
 */
const LEVERS: {
  key: keyof RequestLevers; header: string; label: string; why: string;
  options: { value: string; label: string }[];
}[] = [
  {
    key: "taskType", header: "X-Task-Type", label: "Kind of work",
    why: "Keys the bandit's belief. Two workloads with different names learn separately, so a "
      + "code posterior is never polluted by chat traffic. Left unset, a classifier guesses.",
    options: [
      { value: "", label: "let the gateway classify it" },
      ...["code", "summarize", "extract", "chat", "reasoning"].map((v) => ({ value: v, label: v })),
    ],
  },
  {
    key: "routeMode", header: "X-Route-Mode", label: "If the call fails",
    why: "Availability lets the ladder substitute another model. Consistency pins you to the one "
      + "you asked for - it will refuse rather than answer from something else.",
    options: [
      { value: "", label: "availability (the default)" },
      { value: "availability", label: "availability - substitute if needed" },
      { value: "consistency", label: "consistency - this model or an error" },
    ],
  },
  {
    key: "routePreference", header: "X-Route-Preference", label: "Prefer",
    why: "An ORDERING within what you are already allowed. It never widens the set and never "
      + "excludes anything - it only changes who is tried first.",
    options: [
      { value: "", label: "no preference" },
      { value: "fastest", label: "fastest" },
      { value: "cheapest", label: "cheapest" },
      { value: "balanced", label: "balanced" },
    ],
  },
  {
    key: "cacheControl", header: "X-Cache-Control", label: "Cache",
    why: "Send the same prompt twice to see a hit. no-cache recomputes but still stores the "
      + "result; no-store does neither, so it leaves the cache exactly as it found it.",
    options: [
      { value: "", label: "read and write (normal)" },
      { value: "no-cache", label: "no-cache - recompute, still store" },
      { value: "no-store", label: "no-store - bypass entirely" },
    ],
  },
  {
    key: "tier", header: "X-Routing-Mode", label: "Tier, when no model is named",
    why: "Only consulted for a request that names no model at all. Unrelated to the mode above, "
      + "which is one character different by ruling and never conflated.",
    options: [
      { value: "", label: "inferred from the request" },
      { value: "cost", label: "cost" },
      { value: "balanced", label: "balanced" },
      { value: "quality", label: "quality" },
    ],
  },
];

/**
 * Connect > Playground - send a real request and watch what the gateway did with it.
 *
 * <p><b>Why a standing page.</b> Every gateway surveyed ships a playground; this one had the
 * machinery but only as a WIZARD PAYOFF - {@code SendFirstRequest}, reachable while creating a key
 * and then gone. So the one surface that answers "did my change work?" existed and could not be
 * returned to. Same call path, same header-derived trace, now somewhere you can come back to.
 *
 * <p><b>What makes this one different from the field's.</b> Other playgrounds show you the answer.
 * This one shows the answer AND the routing decision: which name you asked for, what it resolved
 * to, whether the cache served it, which provider took it, whether the fallback ladder walked, and
 * what the provider says it actually ran. Those come from real response headers, reconstructed by
 * {@code reconstructFlow}, which builds a stage only where a header actually backs it - so an
 * absent stage means "no evidence", never "did not happen".
 *
 * <p><b>Nothing here is mocked and the key is never stored.</b> This fires a genuine
 * {@code POST /v1/chat/completions} that is billed, ledgered and counted against limits like any
 * other. The model list is fetched with the same key, so it shows what that key can actually reach
 * rather than the whole catalog - and a refusal here is the key's real scope talking.
 */

const HUE: Record<FlowStage["hue"], string> = {
  sky: "var(--color-aurora-sky)",
  aqua: "#59D3DD",
  iris: "var(--color-primary)",
  violet: "var(--color-aurora-violet)",
  mint: "var(--color-aurora-mint)",
};

const EXAMPLE = "In one sentence, what does an LLM gateway do?";

export default function Playground() {
  const [rawKey, setRawKey] = useState("");
  const [appliedKey, setAppliedKey] = useState<string | null>(null);
  const [model, setModel] = useState("");
  const [prompt, setPrompt] = useState(EXAMPLE);
  const [levers, setLevers] = useState<RequestLevers>({});
  const [history, setHistory] = useState<{ cache: string | null; ms: number }[]>([]);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<CompletionResult | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [elapsed, setElapsed] = useState<number | null>(null);

  // The catalog for THIS key: the picker should offer what the key can reach, not what exists.
  const catalogQ = useQuery({
    queryKey: ["catalog", appliedKey ? "key" : "anon"],
    queryFn: () => fetchCatalog(appliedKey ?? undefined),
    retry: false,
  });

  const options = useMemo(() => {
    const all = sortForDisplay(catalogQ.data?.data ?? []).filter((e) => !isAlias(e));
    return all.map((e) => ({ id: e.id, group: e.object === "model-group" }));
  }, [catalogQ.data]);

  const chosen = model || options[0]?.id || "";
  const canSend = !!appliedKey && !!chosen && prompt.trim().length > 0 && !busy;

  async function send() {
    if (!appliedKey) return;
    setBusy(true);
    setResult(null);
    setFailed(null);
    const started = performance.now();
    try {
      const r = await sendCompletion(appliedKey, chosen, prompt.trim(), levers);
      setResult(r);
      setHistory((h) => [...h.slice(-4),
        { cache: r.headers.cache, ms: Math.round(performance.now() - started) }]);
    } catch (e) {
      // A network-level failure never reaches sendCompletion's own error handling.
      setFailed(e instanceof Error ? e.message : "the request could not be sent");
    } finally {
      setElapsed(Math.round(performance.now() - started));
      setBusy(false);
    }
  }

  const flow = result ? reconstructFlow(result) : [];

  return (
    <div className="mx-auto max-w-[1080px]">
      <header className="mb-4">
        <PageTitle page="playground" className="text-[23px] font-semibold tracking-tight text-ink">Playground</PageTitle>
        <p className="mt-1 max-w-[72ch] text-[13.5px] text-ink-soft">
          Send a real request through the gateway and see exactly what it did with it - which model
          it picked, whether the cache answered, and whether it had to fall back.
        </p>
      </header>

      {/* Said before the button, not after the bill. */}
      <p data-testid="playground-real" className="mb-4 flex items-start gap-2 rounded-(--radius-card) border border-warn/45 bg-warn/[0.07] px-4 py-3 text-[12.5px] leading-relaxed text-[#7a5a14]">
        <TriangleAlert aria-hidden className="mt-0.5 size-4 flex-none" />
        <span>
          <b className="font-semibold">This sends a real request.</b> It reaches a provider, costs
          real money, appears in your logs and counts against your limits - exactly like traffic
          from your own code. Nothing on this page is simulated.
        </span>
      </p>

      <div className="grid gap-4 lg:grid-cols-[minmax(340px,1fr)_minmax(380px,1.1fr)]">
        {/* ── the request ── */}
        <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
          <h2 className="text-[13px] font-semibold text-ink">The request</h2>

          <label className="mt-2.5 block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
              API key
            </span>
            <div className="flex gap-2">
              <input type="password" value={rawKey} onChange={(e) => setRawKey(e.target.value)}
                placeholder="sk-..." aria-label="API key"
                className="min-w-0 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
              <button type="button" data-testid="playground-use-key"
                onClick={() => { setAppliedKey(rawKey.trim() || null); setModel(""); }}
                disabled={!rawKey.trim()}
                className="rounded-(--radius-control) bg-primary px-3 py-1.5 text-[12.5px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
                Use
              </button>
            </div>
            <span className="mt-1 block text-[11px] text-ink-faint">
              Used for this request only, and never stored by this page. Your keys are not
              recoverable from the gateway either, so paste one you kept.
            </span>
          </label>

          <label className="mt-3 block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
              Ask for
            </span>
            <select value={chosen} onChange={(e) => setModel(e.target.value)}
              disabled={!appliedKey} data-testid="playground-model"
              className="w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40 disabled:opacity-50">
              {options.length === 0 && <option value="">{appliedKey ? "nothing this key can reach" : "add a key first"}</option>}
              {options.map((o) => (
                <option key={o.id} value={o.id}>{o.id}{o.group ? "  (group)" : ""}</option>
              ))}
            </select>
            <span className="mt-1 block text-[11px] text-ink-faint">
              {appliedKey
                ? "This list is what your key can reach, read with the key itself. A group lets the gateway choose for you."
                : "Add a key and this fills in with what that key may use."}
            </span>
          </label>

          <label className="mt-3 block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
              Prompt
            </span>
            <textarea value={prompt} onChange={(e) => setPrompt(e.target.value)}
              aria-label="Prompt" rows={5}
              className="w-full resize-y rounded-(--radius-control) border border-hairline bg-ground p-3 text-[13px] leading-relaxed text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
          </label>

          <details className="mt-3 rounded-(--radius-control) border border-hairline">
            <summary className="cursor-pointer px-3 py-2 text-[12px] font-medium text-primary-deep hover:underline">
              Gateway controls ({Object.values(levers).filter(Boolean).length} set)
            </summary>
            <div className="space-y-3 border-t border-hairline px-3 py-2.5">
              <p className="text-[11.5px] leading-relaxed text-ink-soft">
                These are the real per-request headers the gateway reads. Each vocabulary is closed -
                a value it does not know is refused rather than ignored.
              </p>
              {LEVERS.map((lv) => (
                <label key={lv.key} className="block">
                  <span className="flex flex-wrap items-baseline gap-x-2">
                    <span className="text-[11.5px] font-medium text-ink">{lv.label}</span>
                    <span className="font-data text-[10px] text-ink-faint">{lv.header}</span>
                  </span>
                  <select
                    data-testid={`lever-${lv.key}`}
                    value={(levers[lv.key] as string) ?? ""}
                    onChange={(e) => setLevers((l) => ({ ...l, [lv.key]: e.target.value || undefined }))}
                    className="mt-1 w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
                    {lv.options.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                  </select>
                  <span className="mt-0.5 block text-[10.5px] leading-relaxed text-ink-faint">{lv.why}</span>
                </label>
              ))}

              {/*
                The last two levers are not closed vocabularies, so they cannot be selects like the
                rest. A session id is caller-chosen free text and reasoning is a flag, and pretending
                either was a menu would misrepresent what the gateway accepts.
              */}
              <label className="block">
                <span className="flex flex-wrap items-baseline gap-x-2">
                  <span className="text-[11.5px] font-medium text-ink">Session</span>
                  <span className="font-data text-[10px] text-ink-faint">X-Session-Id</span>
                </span>
                <input
                  data-testid="lever-sessionId"
                  value={levers.sessionId ?? ""}
                  onChange={(e) => setLevers((l) => ({ ...l, sessionId: e.target.value || undefined }))}
                  placeholder="any string you choose"
                  className="mt-1 w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                <span className="mt-0.5 block text-[10.5px] leading-relaxed text-ink-faint">
                  Groups calls so a session limit can count them together. It is declared by the
                  caller and never checked, so it is a label for counting - not a boundary, and not
                  something to put a secret or a customer identifier in. Reuse the same string
                  across sends to watch a session limit fill up.
                </span>
              </label>

              <label className="flex items-start gap-2">
                <input
                  type="checkbox"
                  data-testid="lever-includeReasoning"
                  checked={levers.includeReasoning ?? false}
                  onChange={(e) => setLevers((l) => ({ ...l, includeReasoning: e.target.checked || undefined }))}
                  className="mt-0.5 size-3.5 flex-none accent-[var(--color-primary)]" />
                <span>
                  <span className="flex flex-wrap items-baseline gap-x-2">
                    <span className="text-[11.5px] font-medium text-ink">Ask for the reasoning</span>
                    <span className="font-data text-[10px] text-ink-faint">X-Include-Reasoning</span>
                  </span>
                  <span className="mt-0.5 block text-[10.5px] leading-relaxed text-ink-faint">
                    Asks the provider to return its reasoning trace alongside the answer, on models
                    that produce one. A model that does not simply answers as usual, so this is a
                    request rather than a requirement - and reasoning tokens are billed.
                  </span>
                </span>
              </label>
            </div>
          </details>

          <button type="button" onClick={send} disabled={!canSend}
            className="mt-3 flex w-full items-center justify-center gap-2 rounded-(--radius-control) bg-primary px-4 py-2 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
            {busy ? "Sending..." : <><Play aria-hidden className="size-3.5" /> Send</>}
          </button>
          {!appliedKey && (
            <p className="mt-1.5 text-center text-[11.5px] text-ink-faint">A key is needed - this is a real call.</p>
          )}

          {history.length > 1 && (
            <div data-testid="playground-history" className="mt-3 rounded-(--radius-control) bg-surface px-2.5 py-2">
              <p className="text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
                This session
              </p>
              <div className="mt-1 flex flex-wrap gap-1.5">
                {history.map((h, i) => (
                  <span key={i} className={cn("rounded-full px-2 py-0.5 font-data text-[10.5px]",
                    h.cache?.toUpperCase() === "HIT"
                      ? "bg-ok/12 text-[#0c7a5c]" : "bg-ground text-ink-soft")}>
                    {h.cache?.toUpperCase() === "HIT" ? "cache hit" : "miss"} | {ms(h.ms)}
                  </span>
                ))}
              </div>
              <p className="mt-1 text-[10.5px] leading-relaxed text-ink-faint">
                Send the same prompt again and the second one should hit - that is the cache, and
                the time difference is what it buys you.
              </p>
            </div>
          )}
        </section>

        {/* ── what came back ── */}
        <section className="space-y-4">
          {failed && (
            <p role="alert" className="rounded-(--radius-card) border border-danger/35 bg-danger/[0.05] px-4 py-3 text-[12.5px] text-danger">
              {failed}
            </p>
          )}

          {!result && !failed && (
            <div className="flex h-full min-h-[220px] flex-col items-center justify-center rounded-(--radius-card) border border-dashed border-hairline bg-surface/40 px-6 text-center">
              <CornerDownLeft aria-hidden className="size-5 text-ink-faint" />
              <p className="mt-2 text-[13px] font-medium text-ink">Nothing sent yet</p>
              <p className="mt-1 max-w-[40ch] text-[12.5px] leading-relaxed text-ink-soft">
                The answer appears here, and underneath it the route the request took - resolved
                name, cache, provider, and any fallback.
              </p>
            </div>
          )}

          {result && (
            <>
              <div data-testid="playground-answer" className={cn("rounded-(--radius-card) border p-4",
                result.ok ? "border-hairline bg-ground shadow-(--shadow-card)" : "border-danger/30 bg-danger/[0.05]")}>
                <div className="mb-1.5 flex flex-wrap items-center gap-x-2 font-data text-[11px] text-ink-faint">
                  <span>{result.ok ? (result.servedModel ?? "response") : (result.errorType ?? "error")}</span>
                  <span>|</span>
                  <span>{result.status}</span>
                  {elapsed != null && <><span>|</span><span>{elapsed} ms round trip</span></>}
                </div>
                <p className={cn("whitespace-pre-wrap text-[13px] leading-relaxed",
                  result.ok ? "text-ink" : "text-danger")}>
                  {result.content}
                </p>
                {!result.ok && (
                  <p className="mt-2 text-[11.5px] leading-relaxed text-ink-soft">
                    {result.status === 403
                      ? "That is your key's real scope answering. Pick a model it may use, or widen the key."
                      : "A real refusal from the gateway. The message above is the server's own."}
                  </p>
                )}
                {result.usage && (
                  <p className="mt-2 font-data text-[11px] text-ink-faint">
                    {result.usage.total_tokens} tokens ({result.usage.prompt_tokens} in /{" "}
                    {result.usage.completion_tokens} out)
                  </p>
                )}
              </div>

              {flow.length > 0 && (
                <div data-testid="playground-flow" className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
                  <div className="mb-2.5 flex items-center justify-between">
                    <span className="text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
                      What the gateway did
                    </span>
                    {result.headers.traceId && (
                      <span className="font-data text-[10.5px] text-ink-faint" title="trace id">
                        {result.headers.traceId.slice(0, 12)}
                      </span>
                    )}
                  </div>
                  <ol className="space-y-1.5">
                    {flow.map((s) => (
                      <li key={s.key} className="flex items-center gap-3">
                        <span aria-hidden className="size-2 shrink-0 rounded-full" style={{ background: HUE[s.hue] }} />
                        <span className="w-24 shrink-0 text-[12.5px] font-medium text-ink">{s.label}</span>
                        <span className="min-w-0 flex-1 truncate font-data text-[11.5px] text-ink-soft" title={s.detail}>
                          {s.detail}
                        </span>
                      </li>
                    ))}
                  </ol>
                  <p className="mt-2.5 text-[11px] leading-relaxed text-ink-faint">
                    Every line here is backed by a response header the gateway actually sent. A
                    missing step means there was no evidence for it, never that it did not happen.
                  </p>
                </div>
              )}

              <Disclosures result={result} />
            </>
          )}
        </section>
      </div>

      <div className="mt-4">
        <ReadingGuide summary="What the route tells you, and why a step can be missing">
          <Term label="Resolve">
            what you asked for, and what it turned into. They differ when you used a nickname or a
            group - which is the first thing to check when you get a model you did not expect.
          </Term>
          <Term label="Cache">
            appears only on a cache hit, with the similarity score when it was a semantic match. No
            cache line means the request went to a provider.
          </Term>
          <Term label="Route">
            which provider took it, and under which mode. On a group this is where the choosing rule
            landed.
          </Term>
          <Term label="Fallback">
            appears only when more than one model was attempted - so seeing it at all means the
            first choice failed and the ladder walked. Its absence is the normal case.
          </Term>
          <Term label="Provider served">
            what the provider says it actually ran, which can differ from the name you asked for
            when an alias points at a dated snapshot. Absent on cache hits and streamed responses,
            where there is no honest value to report - so absence here is not agreement.
          </Term>
        </ReadingGuide>
      </div>
    </div>
  );
}

/**
 * What the gateway disclosed about this one request, beyond the answer.
 *
 * <p>These headers were all being parsed and thrown away. They are the difference between a
 * playground that proves a key works and one that shows what the product DOES: whether the cache
 * answered and how close the match had to be, which decision id to look up in the learning feed,
 * what the guardrail chain decided, how much limit headroom is left and on WHICH limit, and
 * whether anything failed open and served you anyway.
 *
 * <p>Only rows with a real header render. An absent row is missing evidence, never a zero.
 */
function Disclosures({ result }: { result: CompletionResult }) {
  const h = result.headers;
  const rows: { label: string; value: React.ReactNode; note?: string }[] = [];

  if (h.cache) {
    rows.push({
      label: "Cache",
      value: h.cache.toUpperCase() === "HIT"
        ? `answered from cache${h.cacheSemantic ? " (semantic match)" : " (exact match)"}`
        : "not cached - this went to a provider",
      note: h.cacheSimilarity
        ? `cosine ${h.cacheSimilarity}${h.cacheThreshold ? `, needed ${h.cacheThreshold}` : ""}`
        : undefined,
    });
  }
  if (h.guardrailResult ?? h.guardrails) {
    rows.push({
      label: "Guardrails",
      value: h.guardrailResult ?? h.guardrails ?? "",
      note: "what the chain decided about this request",
    });
  }
  if (h.decisionId) {
    rows.push({
      label: "Decision",
      value: <span className="font-data">{h.decisionId}</span>,
      note: "the router's choice - look this id up under Observe > Learning to see the belief behind it",
    });
  }
  if (h.rateLimitRequests ?? h.rateLimitTokens) {
    rows.push({
      label: "Headroom left",
      value: [h.rateLimitRequests && `${h.rateLimitRequests} requests`,
        h.rateLimitTokens && `${h.rateLimitTokens} tokens`].filter(Boolean).join(", "),
      note: h.rateLimitScope
        ? `on the ${h.rateLimitScope} limit${h.rateLimitDimension ? ` (${h.rateLimitDimension})` : ""}`
        : "which limit this counts against was not disclosed",
    });
  }
  if (h.semanticGroup) {
    rows.push({
      label: "Chosen by description",
      value: h.semanticGroup,
      note: "no model was named, so the gateway matched your text against the groups",
    });
  }
  if (h.degraded) {
    rows.push({
      label: "Served degraded",
      value: h.degraded,
      note: "something failed and was allowed to fail open - you got an answer anyway",
    });
  }
  if (h.missingCapability) {
    rows.push({
      label: "Refused for",
      value: h.missingCapability,
      note: "no model you may use declares this capability",
    });
  }

  if (rows.length === 0) return null;

  return (
    <div data-testid="playground-disclosures"
      className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
      <p className="mb-2 text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
        What else the gateway told us
      </p>
      <dl className="space-y-1.5">
        {rows.map((r) => (
          <div key={r.label} className="flex flex-wrap items-baseline gap-x-2">
            <dt className="w-32 flex-none text-[12px] font-medium text-ink">{r.label}</dt>
            <dd className="min-w-0 flex-1 text-[12px] text-ink-soft">
              {r.value}
              {r.note && <span className="block text-[10.5px] text-ink-faint">{r.note}</span>}
            </dd>
          </div>
        ))}
      </dl>
    </div>
  );
}
