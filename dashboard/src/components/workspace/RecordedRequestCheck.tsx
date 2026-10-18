import { useState } from "react";
import { Link } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { ApiError } from "@/lib/api";
import { observe } from "@/lib/observe";
import { Button } from "@/components/ui/button";
import { useSetupJourney } from "@/lib/setupJourney";

export function RequestCorrelation() {
  const journey = useSetupJourney();
  const receipt = journey?.receipt;
  const [copyError, setCopyError] = useState(false);
  if (!receipt) return null;
  const text = `Response observed: ${receipt.receivedAt}\nHTTP ${receipt.status}\nX-Request-ID: ${receipt.requestId ?? "not supplied"}\nX-Pointsman-Request-ID: ${receipt.gatewayRequestId ?? "not supplied"}\nTrace ID: ${receipt.traceId ?? "not supplied"}`;
  return <section className="collection-toolbar my-4 space-y-3" aria-label="Request correlation">
    <h2 className="font-semibold">Response observed; ledger verification pending</h2>
    <pre className="whitespace-pre-wrap break-all text-xs">{text}</pre>
    <p className="text-xs leading-5">X-Request-ID correlates logs and may be caller supplied. X-Pointsman-Request-ID is the gateway UUID recorded as request_id. Neither is the numeric ledger ID. There is no exact UUID lookup in this console API: browse Requests and enter the numeric ID below. Never assume the latest row is yours.</p>
    <div className="flex flex-wrap gap-3"><Button variant="outline" size="sm" onClick={async () => {try {await navigator.clipboard.writeText(text); setCopyError(false);} catch {setCopyError(true);}}}>Copy correlation</Button>
      <Button asChild variant="outline" size="sm"><Link to="/observe/requests">Find recorded request</Link></Button>
      <Button variant="ghost" size="sm" onClick={() => journey?.remember(null)}>Clear correlation</Button></div>
    {copyError && <p role="status" className="text-xs">Clipboard unavailable. Select and copy the correlation text above.</p>}
    <p className="text-xs text-ink-soft">Held in this signed-in session only. No prompt, answer or credential is carried to inspection. Reloading clears correlation.</p>
  </section>;
}

/** Manual exact authorized lookup; no polling, newest-row heuristic or numeric conversion. */
export function RecordedRequestCheck({ account }: { account: string }) {
  const receipt = useSetupJourney()?.receipt;
  const [input, setInput] = useState("");
  const [id, setId] = useState<number | null>(null);
  const valid = /^\d+$/.test(input) && Number.isSafeInteger(Number(input)) && Number(input) > 0;
  const q = useQuery({
    queryKey: ["onboarding-request", account, id], queryFn: () => observe.request(id!),
    enabled: id !== null, retry: false, refetchOnWindowFocus: false, refetchOnReconnect: false,
    gcTime: 0,
  });
  const r = q.data;
  const matches = !!r && !!receipt?.gatewayRequestId && r.request_id === receipt.gatewayRequestId;
  const mismatched = !!r && !!receipt?.gatewayRequestId && !!r.request_id && !matches;
  return <section className="collection-toolbar space-y-3" aria-label="Verify ledger record">
    <h2 className="font-semibold">Inspect an exact ledger record</h2>
    <p className="text-sm leading-6">Find the numeric ledger ID in Requests. Recording can lag a response; record not yet available is neither successful accounting nor necessarily a failed request. A hidden or missing record may also be outside this account's access. Retry manually after checking the ID and scope.</p>
    <form className="flex flex-wrap items-end gap-3" onSubmit={e => {e.preventDefault(); if (valid) {if (id === Number(input)) void q.refetch(); else setId(Number(input));}}}>
      <label className="text-xs">Ledger request ID<input className="studio-select mt-2 block" value={input} inputMode="numeric" onChange={e => {setInput(e.target.value); setId(null);}} /></label>
      <Button disabled={!valid || q.isFetching}>Verify request</Button>
    </form>
    {id !== null && q.isFetching && <p role="status">Reading that exact record...</p>}
    {q.isError && <div role="alert"><p>{q.error instanceof ApiError && q.error.status === 404 ? "Record not yet available to this account, or ID not found." : "Record verification unavailable. No accounting success established."}</p><Button size="sm" variant="outline" onClick={() => void q.refetch()}>Retry exact record</Button></div>}
    {r && !q.isError && !q.isFetching && <div role="status" className="space-y-2 text-sm">
      <p>{mismatched ? "Correlation mismatch: this is a different request." : matches ? "Gateway UUID matches this ledger record." : "Request correlation unverified. Compare the timestamp, scope and recorded identifiers manually."}</p>
      <p>{r.status != null && r.status >= 200 && r.status < 300 ? `Recorded HTTP ${r.status}; this proves only that recorded status.` : r.status == null ? "Recorded status unknown." : `Recorded HTTP ${r.status}; inspect refusal or failure evidence.`}</p>
      <p className="text-xs">Ledger {r.id} | {r.model ?? "Model unrecorded"} | {r.provider ?? "Provider unrecorded"} | {r.created_at}</p>
      <p className="text-xs">Tokens: {r.total_tokens == null ? "unknown" : r.total_tokens}. Recorded cost: {r.cost_usd == null ? "unknown" : `$${Number(r.cost_usd).toFixed(6)} USD`}. Read at {new Date(q.dataUpdatedAt).toISOString()}.</p>
      <p className="text-xs">Streaming completion, final billing settlement and answer quality need separate evidence. A 2xx header or record is not a certificate for them.</p>
      <Link className="underline" to={`/observe/investigate?id=${r.id}`}>Investigate this record</Link>
    </div>}
  </section>;
}
