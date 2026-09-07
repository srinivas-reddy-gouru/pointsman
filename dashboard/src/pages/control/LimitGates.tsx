import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { hierarchy, type EffectiveLimits, type OrgRow } from "@/lib/hierarchy";
import { keys as keysApi } from "@/lib/keys";
import { cn } from "@/lib/utils";
import { bindingLabel } from "@/pages/control/gateBinding";

/**
 * The four gates: which level's cap binds one key, per metric - and the exact refusal.
 *
 * <p>Lives in the canvas's Limits drawer. The question it answers is the one the Budgets page
 * cannot: not "what caps exist" but "for THIS caller, which gate closes first, and what does
 * their code have to handle when it does".
 *
 * <h2>Server truth, labeled - never recomputed</h2>
 *
 * <p>M-EFFECTIVE-FROM-SERVER holds here as everywhere: the effective cap and the ceiling's source
 * come from {@code GET /admin/keys/{id}/effective-limits} verbatim. The one derivation this
 * component makes is a LABELING, not a computation: it compares the server's own numbers to say
 * which of them the effective equals ("the key's own cap" vs "the org ceiling"). It never takes a
 * min of anything.
 *
 * <h2>The refusal preview is pinned, not copied</h2>
 *
 * <p>The refusal shown is the real wire shape from
 * {@code GatewayExceptionHandler.handleRateLimitDenied}: HTTP 429, the OpenAI-compatible envelope
 * with {@code type: rate_limit_error} and {@code code: rate_limit_exceeded}, the message
 * {@code "Rate limit exceeded on <dimension> (<scope> scope)."}, and the
 * {@code Retry-After} / {@code X-RateLimit-Dimension} / {@code X-RateLimit-Scope} headers. The
 * design pitch for this page sketched {@code "type": "budget_exceeded"} - which is wrong twice
 * over (a cap refusal is {@code rate_limit_error}; {@code budget_exhausted} is the SEPARATE 402
 * affordability refusal) - and that sketch surviving into the product is exactly what the pinning
 * test exists to prevent. The Retry-After VALUE is jittered per dimension at refusal time; the
 * preview labels it as such rather than pretending a number.
 */

const METRICS: { key: keyof Pick<EffectiveLimits, "rpm" | "tpm" | "budget_usd" | "concurrency">;
  label: string; dimension: string; unit: string }[] = [
  { key: "rpm", label: "Requests / minute", dimension: "rpm", unit: "req/min" },
  { key: "tpm", label: "Tokens / minute", dimension: "tpm", unit: "tok/min" },
  { key: "budget_usd", label: "Budget", dimension: "budget", unit: "USD / window" },
  { key: "concurrency", label: "Concurrency", dimension: "concurrency", unit: "in flight" },
];

export default function LimitGates({ orgs }: { orgs: OrgRow[] }) {
  const [orgId, setOrgId] = useState<string>("");
  const [keyId, setKeyId] = useState<string>("");
  const [metric, setMetric] = useState<(typeof METRICS)[number]>(METRICS[2]);

  const keysQ = useQuery({
    queryKey: ["canvas-keys", orgId],
    queryFn: () => keysApi.list(orgId),
    enabled: orgId !== "",
  });
  const limitsQ = useQuery({
    queryKey: ["canvas-key-limits", keyId],
    queryFn: () => hierarchy.effectiveLimits("key", keyId),
    enabled: keyId !== "",
  });
  const lim = limitsQ.data;

  return (
    <div data-testid="limit-gates">
      <div className="flex flex-wrap items-center gap-2">
        <select data-testid="gates-org" value={orgId}
          onChange={(e) => { setOrgId(e.target.value); setKeyId(""); }}
          className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
          <option value="">pick an organization...</option>
          {orgs.map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
        </select>
        <select data-testid="gates-key" value={keyId} onChange={(e) => setKeyId(e.target.value)}
          disabled={orgId === "" || keysQ.isLoading}
          className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40 disabled:opacity-40">
          <option value="">{orgId === "" ? "a key" : "pick a key..."}</option>
          {(keysQ.data ?? []).map((k) => (
            <option key={k.id} value={k.id}>{k.label ?? k.key_prefix}</option>
          ))}
        </select>
      </div>

      {keyId !== "" && lim && (
        <>
          <div className="mt-3 grid gap-2 sm:grid-cols-2 lg:grid-cols-4">
            {METRICS.map((m) => {
              const v = lim[m.key];
              const binds = bindingLabel(v);
              const selected = metric.key === m.key;
              return (
                <button key={m.key} type="button" data-testid={`gate-${m.key}`}
                  onClick={() => setMetric(m)}
                  className={cn(
                    "rounded-(--radius-control) border px-3 py-2.5 text-left transition-colors",
                    selected ? "border-primary/50 bg-primary-wash" : "border-hairline bg-ground hover:bg-surface",
                  )}>
                  <div className="text-[10.5px] font-medium uppercase tracking-[0.07em] text-ink-faint">
                    {m.label}
                  </div>
                  <div className="mt-0.5 font-data text-[13px] text-ink">
                    {v.effective == null ? "uncapped" : `${v.effective} ${m.unit}`}
                  </div>
                  <div className={cn("mt-0.5 text-[11px]",
                    v.effective == null ? "text-ink-faint" : "text-ink-soft")}>
                    {v.effective == null ? "no level caps this" : `binds at ${binds}`}
                  </div>
                </button>
              );
            })}
          </div>

          {lim[metric.key].effective != null ? (
            <div className="mt-3">
              <div className="mb-1 text-[11px] text-ink-faint">
                what the caller's code has to handle when the {metric.label.toLowerCase()} gate closes
              </div>
              <pre data-testid="refusal-preview"
                className="overflow-x-auto rounded-(--radius-control) bg-[#0d1220] px-3.5 py-3 font-data text-[11.5px] leading-relaxed text-[#dfe5f4]">
{`HTTP/1.1 429 Too Many Requests
Retry-After: <computed at refusal - jittered per dimension>
X-RateLimit-Dimension: ${metric.dimension}
X-RateLimit-Scope: <the level that fired>

{"error":{"message":"Rate limit exceeded on ${metric.dimension} (<scope> scope).","type":"rate_limit_error","param":null,"code":"rate_limit_exceeded"}}`}
              </pre>
              <p className="mt-1.5 max-w-[78ch] text-[11.5px] leading-relaxed text-ink-faint">
                This is the cap refusal's real shape - a 429 with the metric and level named, so a
                caller can tell a throttle from an outage. A budget cap firing looks like this too
                (dimension <span className="font-data">budget</span>); the separate{" "}
                <span className="font-data">402 budget_exhausted</span> means something different -
                no affordable model, not a cap.
              </p>
            </div>
          ) : (
            <p className="mt-3 text-[12px] text-ink-soft">
              Nothing caps {metric.label.toLowerCase()} for this key - no gate to preview.
            </p>
          )}
        </>
      )}
      {keyId !== "" && limitsQ.isError && (
        <p className="mt-3 text-[12px] text-danger">The key's limits could not be read.</p>
      )}
    </div>
  );
}
