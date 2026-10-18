import { DispatchHistory } from "@/components/observe/DispatchHistory";
import { useAuth } from "@/auth/AuthContext";
import { useState } from "react";
import { useSearchParams, Link } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { observe } from "@/lib/observe";
import { downloadText } from "@/lib/delivery";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function Investigate() {
  const { me } = useAuth();
  const [params, setParams] = useSearchParams();
  const raw = params.get("id") ?? "";
  const n = Number(raw);
  const valid = /^\d+$/.test(raw) && Number.isSafeInteger(n) && n > 0;
  const [input, setInput] = useState(raw);
  const q = useQuery({
    queryKey: ["investigation", raw, me?.accountId],
    queryFn: () => observe.request(n),
    enabled: valid && !!me,
    retry: false,
  });
  const r = q.data;
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="investigate">Request investigation</PageTitle>
        <p className="text-sm text-ink-soft">
          Start with one recorded request. Preserve observed facts and follow
          its identifiers. Numeric ledger IDs are separate from X-Request-ID log correlation and X-Pointsman-Request-ID gateway UUIDs. A recorded status does not establish streaming completion, final billing settlement or answer quality.
        </p>
      </header>
      <form
        className="collection-toolbar flex flex-wrap items-end gap-3"
        onSubmit={(e) => {
          e.preventDefault();
          setParams({ id: input.trim() });
        }}
      >
        <label className="text-xs">
          Ledger request ID
          <input
            className="studio-select mt-2 block"
            value={input}
            onChange={(e) => setInput(e.target.value)}
          />
        </label>
        <Button
          disabled={
            !/^\d+$/.test(input) ||
            !Number.isSafeInteger(Number(input)) ||
            Number(input) < 1
          }
        >
          Inspect request
        </Button>
      </form>
      {q.isError && (
        <QueryProblem
          title="Could not read this request"
          onRetry={() => void q.refetch()}
        />
      )}
      {r && !q.isError && (
        <>
          <section className="collection-toolbar space-y-4">
            <div className="flex flex-wrap justify-between gap-3">
              <h2 className="font-semibold">Ledger record {r.id}</h2>
              <Button
                variant="outline"
                onClick={() =>
                  downloadText(
                    `request-${r.id}-evidence.json`,
                    JSON.stringify(
                      {
                        schema: "pointsman-request-evidence/v1",
                        retrieved_at: new Date(q.dataUpdatedAt).toISOString(),
                        source: "GET /admin/observe/requests/:id",
                        record: r,
                        limitations: [
                          "Ledger record only; no inferred decision-log join",
                          "Trace ID identifies tracing context, not a complete trace payload",
                        ],
                      },
                      null,
                      2,
                    ),
                  )
                }
              >
                Export recorded evidence
              </Button>
            </div>
            <div className="grid md:grid-cols-3 gap-4">
              {[
                [
                  "Outcome",
                  r.status === null ? "Unrecorded" : `HTTP ${r.status}`,
                ],
                ["Model", r.model ?? "Unrecorded"],
                ["Provider", r.provider ?? "Unrecorded"],
                ["Recorded cost", r.cost_usd == null ? "Unknown" : `$${Number(r.cost_usd).toFixed(6)}`],
                ["Tokens", r.total_tokens == null ? "Unknown" : String(r.total_tokens)],
                [
                  "Latency",
                  r.latency_ms === null ? "Unrecorded" : `${r.latency_ms} ms`,
                ],
                ["Cache", r.cache_hit ? "Cache hit" : "No cache hit recorded"],
                ["Error", r.error_type ?? "None recorded"],
                ["Timestamp", r.created_at],
              ].map(([label, value]) => (
                <div key={label}>
                  <p className="text-xs text-ink-faint">{label}</p>
                  <p className="mt-1 text-sm font-medium break-all">{value}</p>
                </div>
              ))}
            </div>
          </section>
          <section className="collection-toolbar space-y-3">
            <h2 className="font-semibold">Scope and correlation</h2>
            <dl className="text-xs space-y-2">
              {[
                ["Organization", r.org_id],
                ["Application", r.app_id],
                ["User", r.user_id],
                ["API key ID", r.api_key_id],
                ["Trace ID", r.trace_id],
                ["Internal request UUID", r.request_id],
              ].map(([label, value]) => (
                <div key={label}>
                  <dt className="text-ink-faint">{label}</dt>
                  <dd className="font-data break-all">
                    {value ?? "Not recorded"}
                  </dd>
                </div>
              ))}
            </dl>
            <p className="text-xs">
              Use the exact trace ID in your configured trace backend for
              attempts and guardrail spans. This ledger API does not expose a
              decision ID or trace payload, so no event is joined by time/model
              guesswork.
            </p>
          </section>
          <DispatchHistory key={r.id} id={r.id} />
          <section className="collection-toolbar space-y-3">
            <h2 className="font-semibold">Next investigation steps</h2>
            <p className="text-sm">
              {r.error_type?.startsWith("budget_")
                ? "Inspect budget usage and current trust state. Current state may differ from request-time state; preserve both timestamps."
                : r.status !== null && r.status >= 400
                  ? "Use the recorded error and trace to inspect the rejecting stage. A failed request may still have recorded provider spend."
                  : "Compare the recorded model, usage and cache outcome with the request intent. Inspect the trace for fallback and selection reasons."}
            </p>
            <div className="flex flex-wrap gap-3">
              <Link
                className="text-primary-deep text-sm"
                to="/observe/budget-usage"
              >
                Budget usage
              </Link>
              <Link
                className="text-primary-deep text-sm"
                to="/observe/learning"
              >
                Learning decisions
              </Link>
              <Link
                className="text-primary-deep text-sm"
                to="/observe/guardrail-health"
              >
                Guardrail health
              </Link>
            </div>
            <p className="text-xs">
              These are separate investigation views, not automatically
              correlated evidence. Pre-authentication failures without an
              attributed ledger row must be investigated through logs/metrics.
            </p>
          </section>
        </>
      )}
    </div>
  );
}
