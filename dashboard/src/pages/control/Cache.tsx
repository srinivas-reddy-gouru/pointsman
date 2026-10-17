import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { Link } from "react-router-dom";
import { ArrowRight } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useQuery } from "@tanstack/react-query";
import { control, type CacheProbeResponse } from "@/lib/control";
import { ApiError } from "@/lib/api";
import { ConfigCard, ConfigRow } from "@/components/control/ConfigEntry";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";

/**
 * Control › Cache — the honest read surface (P5a). The page tells the pipeline's story
 * (L1 exact → semantic match → L2 vector) with its live knobs. The cosine threshold is the
 * ONE live-tunable value in the whole config surface — its copy names the operator's
 * actuator flow (without linking or proxying it; that endpoint is network-restricted).
 *
 * Phase 3 FE adds the pair-probe: "are these two prompts the same, to this cache?" —
 * answered by the SERVER's own embedder and verifier (POST /admin/cache/probe), so the one
 * live-tunable value becomes tunable with evidence instead of vibes. A gateway that does
 * not serve the endpoint yet gets the honest absence, never a client-side simulation.
 */
export default function ControlCache() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  if (q.isError) return <QueryProblem title="Could not load cache" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading cache..." />;
  const entries = q.data.cache;

  const pick = (suffix: string) => entries.filter((e) => e.key.includes(suffix));
  const l1 = pick(".l1.");
  const threshold = entries.find((e) => e.key === "pointsman.cache.modalities.text.threshold");
  const l2 = entries.filter((e) => e.key.includes(".l2.") || e.key === "pointsman.cache.model-ttl-hours");
  const general = entries.filter((e) => !l1.includes(e) && !l2.includes(e) && e !== threshold);

  return (
    <div className="space-y-5">
      <header>
        <Link to="/control/readiness" className="text-sm text-primary-deep">Operational readiness</Link>
        <PageTitle page="cache" className="text-2xl font-semibold tracking-tight text-ink">Cache</PageTitle>
        <p className="mt-1 max-w-2xl text-sm text-ink-soft">
          L1 reuses exact matches in process memory. L2 can reuse semantically similar prompts
          when the threshold, verifier and request contract allow it.
        </p>
        <Button asChild variant="outline" size="sm" className="mt-3"><Link to="/control/studio?area=cache">Explore the cache sandbox<ArrowRight aria-hidden /></Link></Button>
      </header>

      <ReadingGuide summary="Why a chat workload's hit rate looks low, and why that is the cache working">
        <Term label="A follow-up turn only hits after an identical prior conversation.">
          The default context mode folds every earlier turn into the cache key byte-exactly, so turn
          three matches only if turns one and two matched too. That is deliberate: it is what makes
          it impossible to serve a follow-up an answer from someone else's thread.
        </Term>
        <Term label="So a low hit rate on conversational traffic is the correct result, not a broken cache.">
          Multi-turn chat is the obvious workload for an LLM gateway, and it is the one this cache
          can help least. Repeated single-turn questions - support macros, classification, retrieval
          prompts, evaluation runs - are where the hit rate climbs.
        </Term>
        <Term label="The looser context modes trade that guarantee away.">
          Modes that condense or drop prior turns hit more often and can collide across different
          conversations. Read docs/semantic-cache.md section 3.5 before enabling one, and pair it
          with lexical verification.
        </Term>
      </ReadingGuide>

      <ProbePanel />

      <ConfigCard title="The cache" entries={general} />
      <ConfigCard title="L1 - exact match, in process" entries={l1} />
      <ConfigCard title="L2 - semantic match">
        {threshold && (
          <>
            <ConfigRow entry={threshold} />
            <p data-testid="threshold-actuator-copy" className="border-b border-hairline px-4 pb-3 pt-1 text-[12px] text-ink-faint">
              Operators retune this on a running instance via the management port's
              <code className="mx-1 font-data">POST /actuator/env</code> +
              <code className="mx-1 font-data">POST /actuator/refresh</code> flow - network-restricted
              by deployment, so this page reports it rather than proxying it.
            </p>
          </>
        )}
        {l2.map((e) => <ConfigRow key={e.key} entry={e} />)}
      </ConfigCard>
    </div>
  );
}

/**
 * The pair-probe. Two rules carry it:
 *
 * 1. Every number and every verdict is the server's - the panel formats, it never computes a
 *    similarity, applies a threshold, or runs a verifier client-side. On a gateway without the
 *    endpoint (404) it says exactly that instead of degrading to a guess.
 * 2. A gate verdict names WHICH text fired it and shows no numbers past the gate, mirroring the
 *    wire (null means null, not zero).
 */
function ProbePanel() {
  const [textA, setTextA] = useState("What is your refund policy for annual plans?");
  const [textB, setTextB] = useState("How do I get my money back on a yearly subscription?");
  const [submitted, setSubmitted] = useState<{ a: string; b: string; n: number } | null>(null);

  const probeQ = useQuery({
    queryKey: ["cache-probe", submitted],
    queryFn: () => control.cacheProbe(submitted!.a, submitted!.b),
    enabled: submitted != null,
    retry: false,
  });

  const notServed = probeQ.error instanceof ApiError && probeQ.error.status === 404;
  const res = probeQ.data;

  return (
    <section data-testid="cache-probe-panel" className="rounded-[12px] border border-hairline p-4">
      <h2 className="text-[15px] font-semibold text-ink">Will these two hit?</h2>
      <p className="mt-0.5 max-w-2xl text-[12.5px] text-ink-soft">
        Text A plays the incoming request, text B the answer already in the cache. The gateway's
        own embedder and verifier judge the pair - the same code that decides on live traffic.
      </p>

      <div className="mt-3 grid gap-2 sm:grid-cols-2">
        <textarea value={textA} onChange={(e) => setTextA(e.target.value)} aria-label="Probe text A"
          className="min-h-[56px] w-full resize-y rounded-(--radius-control) border border-hairline px-3 py-2 font-data text-[12px] text-ink outline-none" />
        <textarea value={textB} onChange={(e) => setTextB(e.target.value)} aria-label="Probe text B"
          className="min-h-[56px] w-full resize-y rounded-(--radius-control) border border-hairline px-3 py-2 font-data text-[12px] text-ink outline-none" />
      </div>

      <div className="mt-2 flex flex-wrap items-center gap-3">
        <button type="button" disabled={probeQ.isFetching}
          onClick={() => setSubmitted((prev) => ({ a: textA, b: textB, n: (prev?.n ?? 0) + 1 }))}
          className="rounded-(--radius-control) bg-primary px-4 py-1.5 text-[12.5px] font-medium text-white">
          {res || probeQ.error ? "Probe again" : "Probe"}
        </button>
        <span data-testid="cache-probe-fineprint" className="text-[11px] text-ink-faint">
          Read-only: writes nothing, serves nothing. Assumes both requests share tenant, model,
          temperature, system prompt and prior context - different contracts never meet.
        </span>
      </div>

      {notServed && (
        <p data-testid="cache-probe-absent" className="mt-3 rounded-[10px] border border-hairline bg-surface px-3 py-2 text-[12.5px] text-ink-soft">
          This gateway does not serve <code className="font-data">POST /admin/cache/probe</code> yet
          (it ships with the Phase 3 backend seams), so there is no honest answer to show - the
          panel does not guess similarities client-side.
        </p>
      )}
      {probeQ.error && !notServed && (
        <p data-testid="cache-probe-error" className="mt-3 text-[12.5px] text-danger">
          The probe failed: {(probeQ.error as Error).message}
        </p>
      )}

      {res && !probeQ.isFetching && <ProbeResult res={res} />}
    </section>
  );
}

function ProbeResult({ res }: { res: CacheProbeResponse }) {
  const s = res.semantic;
  const pct = (v: number) => `${(v * 100).toFixed(1).replace(/\.0$/, "")}%`;

  let verdict: { tone: "ok" | "warn" | "miss"; text: string };
  if (res.identical) {
    verdict = { tone: "ok", text: "Byte-identical: L1 serves the repeat from process memory. The semantic tier never needs to weigh in." };
  } else if (s.outcome === "skipped-short") {
    verdict = {
      tone: "miss",
      text: s.gated_text === "a"
        ? "Text A is under the minimum prompt length, so the semantic tier never sees the request - it goes to a provider."
        : "Text B is under the minimum prompt length - an entry this short is never written, so there is nothing to hit.",
    };
  } else if (s.outcome === "skipped-window") {
    verdict = {
      tone: "miss",
      text: `Text ${s.gated_text === "a" ? "A" : "B"} exceeds the embedder's window. The semantic tier is skipped entirely rather than matching a fragment of it.`,
    };
  } else if (s.outcome === "unready") {
    verdict = { tone: "miss", text: "The text embedder is absent, still warming, or the text modality is off - the live path would miss for the same reason." };
  } else if (s.would_hit) {
    verdict = { tone: "ok", text: "Would hit: the pair clears the similarity bar and the verifier accepts it." };
  } else if (s.clears_threshold && s.verifier_accepts === false) {
    verdict = { tone: "warn", text: "Close in embedding space but rejected by the verifier: too few shared words. This is the false-positive guard doing its job." };
  } else {
    verdict = { tone: "miss", text: "Would miss: not similar enough to clear the bar." };
  }

  const toneClass = verdict.tone === "ok" ? "bg-ok/10 text-[#0c7a5c]"
    : verdict.tone === "warn" ? "bg-warn/12 text-[#9a6516]" : "bg-surface text-ink-soft";

  return (
    <div data-testid="cache-probe-result" className="mt-3 space-y-2">
      <p data-testid="cache-probe-verdict" className={`rounded-[10px] px-3 py-2 text-[12.5px] ${toneClass}`}>
        {verdict.text}
      </p>
      <div className="flex flex-wrap items-center gap-2 text-[11.5px] text-ink-soft">
        {s.similarity != null && (
          <span data-testid="cache-probe-similarity" className="rounded-md border border-hairline px-2 py-0.5 font-data">
            {pct(s.similarity)} similar
          </span>
        )}
        <span data-testid="cache-probe-threshold" className="rounded-md border border-hairline px-2 py-0.5 font-data">
          bar: at least {pct(res.threshold)}
        </span>
        <span className="rounded-md border border-hairline px-2 py-0.5 font-data">
          verification: {res.verification}
        </span>
        {!res.cache_enabled && (
          <span data-testid="cache-probe-disabled-note" className="text-ink-faint">
            The cache is off right now - these verdicts describe what will happen when it is on.
          </span>
        )}
      </div>
    </div>
  );
}
