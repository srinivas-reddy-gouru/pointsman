import { RequestCorrelation, RecordedRequestCheck } from "@/components/workspace/RecordedRequestCheck";
import { useSetupJourney } from "@/lib/setupJourney";
import { OrganizationPicker } from "@/components/workspace/OrganizationPicker";
import { Link } from "react-router-dom";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem, RefreshControls } from "@/components/observe/QueryStatus";
import { useMemo, useRef, useState } from "react";
import { usePersistedState, ORG_KEY } from "@/lib/usePersistedState";
import { useQuery } from "@tanstack/react-query";
import { Info } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Badge } from "@/components/ui/badge";
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription } from "@/components/ui/dialog";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { useAuth } from "@/auth/AuthContext";
import { ms } from "@/lib/format";
import { observe, type LedgerRequest, type RequestFilters } from "@/lib/observe";
import { orgs } from "@/lib/orgs";

/**
 * Observe → Requests (P4a, widened by Phase A): EVERY client request from the usage ledger —
 * successes AND terminal failures (one row, final status, the error grammar the client saw).
 * The one remaining boundary: pre-auth failures (401s, bad keys) have no org to attribute to
 * and live in metrics/logs (the info line says exactly that). The routing narrative lives in
 * the request's TRACE — this page shows the trace id as the handle (P4c wires the waterfall).
 */
export default function Requests() {
  const { me } = useAuth();
  const guide = useSetupJourney();

  // org resolution mirrors Keys.tsx: TENANT_ADMIN/VIEWER use their own; ADMIN picks.
  const orgList = useQuery({ queryKey: ["orgs"], queryFn: orgs.first, enabled: me?.orgId == null });
  const [pickedOrg, setPickedOrg] = usePersistedState<string | null>(ORG_KEY, null);
  const orgId = me?.orgId ?? pickedOrg ?? (orgList.data && orgList.data[0]?.id) ?? null;

  const [live, setLive] = useState(true);
  const [model, setModel] = useState("");
  const [cache, setCache] = useState<"any" | "hit" | "miss">("any");
  const [outcome, setOutcome] = useState<"any" | "success" | "failure">("any");
  const [page, setPage] = useState(0);
  const detailTrigger = useRef<HTMLButtonElement | null>(null);
  const [detail, setDetail] = useState<LedgerRequest | null>(null);

  const filters = useMemo<RequestFilters>(() => ({
    model: model.trim() || undefined,
    cache_hit: cache === "any" ? undefined : cache === "hit",
    outcome: outcome === "any" ? undefined : outcome,
    page,
    size: 25,
  }), [model, cache, outcome, page]);

  const list = useQuery({
    refetchOnWindowFocus: live && page === 0 && !detail,
    refetchOnReconnect: live && page === 0 && !detail,
    refetchInterval: live && page === 0 && !detail ? 10_000 : false,   // live like BeliefState - the observe cadence
    queryKey: ["observe-requests", orgId, filters],
    queryFn: () => observe.requests(orgId!, filters),
    enabled: !!orgId,
  });

  const rows = list.data?.items ?? [];
  const totalPages = list.data?.total_pages ?? 0;
  const hasFilters = model.trim() !== "" || cache !== "any" || outcome !== "any";
  function clearFilters() { setModel(""); setCache("any"); setOutcome("any"); setPage(0); }

  return (
    <div>
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div>
          <PageTitle page="requests" className="text-2xl font-semibold tracking-tight text-ink">Requests</PageTitle>
          <p className="mt-1 text-sm text-ink-soft">Every request, from the usage ledger - what ran, what it cost, what failed.</p>
        </div>
        {me?.orgId == null && (
          <div className="w-56">
            <Label htmlFor="rq-org" className="sr-only">Organization</Label>
            <OrganizationPicker label="Organization" value={orgId ?? ""} onChange={v => { setPickedOrg(v); setPage(0); }} />
          </div>
        )}
      </div>

      <RequestCorrelation />
      {guide?.receipt && me && <RecordedRequestCheck key={me.accountId} account={me.accountId} />}
      <p className="mt-3 text-xs text-ink-soft">Recorded outcomes may lag responses. Numeric ledger IDs differ from log correlation and gateway UUIDs. A recorded status is not proof of stream completion, billing settlement or answer quality; missing usage and cost remain unknown.</p>
      <div className="mt-4">
        <RefreshControls updatedAt={list.dataUpdatedAt} fetching={list.isFetching} live={live && page === 0 && !detail}
          disabled={!orgId || page > 0 || !!detail} onLiveChange={setLive} onRefresh={() => void list.refetch()} />
        {page > 0 && <p className="mt-1 text-xs text-ink-faint">Auto-refresh pauses while you browse older requests.</p>}
      </div>
      {/* filters + the honest-absence note */}
      <div className="mt-5 flex flex-wrap items-end gap-3">
        <div className="space-y-1.5">
          <Label htmlFor="rq-model">Model</Label>
          <Input id="rq-model" className="h-9 w-52 font-data" value={model} placeholder="gpt-4o-mini"
            onChange={(e) => { setModel(e.target.value); setPage(0); }} />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="rq-cache">Cache</Label>
          <Select value={cache} onValueChange={(v) => { setCache(v as typeof cache); setPage(0); }}>
            <SelectTrigger id="rq-cache" className="h-9 w-32"><SelectValue /></SelectTrigger>
            <SelectContent>
              <SelectItem value="any">Any</SelectItem>
              <SelectItem value="hit">Cache hit</SelectItem>
              <SelectItem value="miss">Provider call</SelectItem>
            </SelectContent>
          </Select>
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="rq-outcome">Status</Label>
          <Select value={outcome} onValueChange={(v) => { setOutcome(v as typeof outcome); setPage(0); }}>
            <SelectTrigger id="rq-outcome" className="h-9 w-36"><SelectValue /></SelectTrigger>
            <SelectContent>
              <SelectItem value="any">Any</SelectItem>
              <SelectItem value="success">HTTP &lt; 400</SelectItem>
              <SelectItem value="failure">HTTP ≥ 400</SelectItem>
            </SelectContent>
          </Select>
        </div>
        {hasFilters && <Button variant="ghost" size="sm" onClick={clearFilters}>Clear filters</Button>}
        <p className="flex items-center gap-1.5 pb-2 text-xs text-ink-faint">
          <Info className="size-3.5 shrink-0" aria-hidden />
          Attributable recorded requests appear here; recording may lag. Pre-auth failures (bad or missing keys) appear in metrics and logs.
        </p>
      </div>

      {orgList.isError && <QueryProblem title="Could not load organizations" onRetry={() => void orgList.refetch()} />}
      {list.isError && <QueryProblem title="Could not refresh requests" stale={!!list.data} onRetry={() => void list.refetch()} />}
      {!orgId ? (
        orgList.isLoading ? <QueryLoading label="Loading organizations..." /> : !orgList.isError &&
          <p role="status" className="mt-6 text-sm text-ink-soft">No organization is available. Ask your administrator to set up an organization before inspecting requests.</p>
      ) : list.isLoading ? <QueryLoading label="Loading requests..." /> : !list.data ? null : rows.length === 0 ? (
        <div className="mt-6 rounded-(--radius-card) border border-hairline bg-surface/50 p-10 text-center text-sm text-ink-soft">
          <h2 className="font-medium text-ink">{hasFilters ? "No requests match your filters" : "No requests recorded yet"}</h2>
          <p className="mt-2">{hasFilters ? "Try another model or clear the filters to see more requests." : "Send a Chat Completions request using a key for this organization. Its result will appear here."}</p>
          {hasFilters && <Button className="mt-4" variant="outline" onClick={clearFilters}>Show all requests</Button>}
        </div>
      ) : (
        <RegistryTable className="mt-4" head={
          <><Th>When</Th><Th>Status</Th><Th>Model</Th><Th className="text-right">Latency</Th><Th className="text-right">Tokens</Th><Th className="text-right">Cost</Th><Th>Cache</Th><Th>Trace</Th><Th><span className="sr-only">Details</span></Th></>
        }>
          {rows.map((r) => {
            const failed = (r.status ?? 200) >= 400;
            return (
            <tr key={r.id} className="cursor-pointer hover:bg-surface/50" onClick={(event) => { detailTrigger.current = event.currentTarget.querySelector("button"); setDetail(r); }}>
              <Td className="font-data text-ink-soft">{new Date(r.created_at).toLocaleString()}</Td>
              <Td>
                {failed
                  ? <Badge variant="danger"><span className="font-data">{r.status} {r.error_type ?? ""}</span></Badge>
                  : r.status == null ? <Badge variant="neutral">Unrecorded status</Badge> : <Badge variant="ok"><span className="font-data">{r.status}</span></Badge>}
              </Td>
              <Td><span className="font-data text-ink">{r.model ?? "-"}</span></Td>
              <Td className="text-right font-data text-ink-soft">{ms(r.latency_ms)}</Td>
              <Td className="text-right font-data text-ink-soft">{failed ? "-" : r.total_tokens ?? "Unknown"}</Td>
              <Td className="text-right font-data text-ink">{r.cost_usd == null ? "Unknown" : failed || r.cache_hit ? "-" : `$${Number(r.cost_usd).toFixed(6)}`}</Td>
              <Td>{failed ? <span className="text-ink-faint">-</span> : r.cache_hit ? <Badge variant="ok">hit</Badge> : <Badge variant="neutral">miss</Badge>}</Td>
              <Td className="font-data text-xs text-ink-faint">{r.trace_id ? r.trace_id.slice(0, 12) : "-"}</Td>
              <Td><Button variant="ghost" size="sm" aria-label={`View request ${r.id}`} onClick={(event) => { event.stopPropagation(); detailTrigger.current = event.currentTarget; setDetail(r); }}>View</Button></Td>
            </tr>
            );
          })}
        </RegistryTable>
      )}

      {totalPages > 1 && (
        <div className="mt-3 flex items-center justify-end gap-2 text-sm text-ink-soft">
          <Button variant="outline" size="sm" disabled={page === 0} onClick={() => setPage((p) => p - 1)}>Newer</Button>
          <span className="font-data text-xs">{page + 1} / {totalPages}</span>
          <Button variant="outline" size="sm" disabled={page >= totalPages - 1} onClick={() => setPage((p) => p + 1)}>Older</Button>
        </div>
      )}

      <Dialog open={!!detail} onOpenChange={(o) => { if (!o) setDetail(null); }}>
        <DialogContent onCloseAutoFocus={(event) => { event.preventDefault(); detailTrigger.current?.focus(); }}>
          <DialogHeader><DialogTitle>Request detail</DialogTitle><DialogDescription>Recorded outcome, usage and trace information for this request.</DialogDescription></DialogHeader>
          {detail && <RequestDetail r={detail} />}
        </DialogContent>
      </Dialog>
    </div>
  );
}

/** The ledger row's story — only-present fields, and BOTH trace states designed. */
function RequestDetail({ r }: { r: LedgerRequest }) {
  const failed = (r.status ?? 200) >= 400;
  const fields: [string, React.ReactNode][] = [["Ledger ID", String(r.id)]];
  fields.push(["Status", r.status == null ? <span>Unrecorded</span> : failed
    ? <span className="font-data text-danger">{r.status} | {r.error_type ?? "error"}</span>
    : <span className="font-data text-ok">{r.status ?? 200}</span>]);
  if (r.model) fields.push([failed ? "Requested model" : "Served model", <span className="font-data">{r.model}</span>]);
  if (!failed && r.provider) fields.push(["Provider", r.provider]);
  fields.push(["When", <span className="font-data">{new Date(r.created_at).toLocaleString()}</span>]);
  if (r.latency_ms != null) fields.push(["Latency", <span className="font-data">{ms(r.latency_ms)}</span>]);
  // tokens/cost: only on successes — a "0 tokens" line on an error is noise (P3 only-present rule)
  if (!failed) {
    fields.push(["Tokens", <span className="font-data">{r.total_tokens ?? "Unknown"} ({r.prompt_tokens ?? "unknown"} in / {r.completion_tokens ?? "unknown"} out)</span>]);
    fields.push(["Recorded cost", <span className="font-data">{r.cost_usd == null ? "Unknown" : `$${Number(r.cost_usd).toFixed(6)}`}</span>]);
  }
  // only-present scope fields (null = the scope doesn't apply to the key)
  if (r.api_key_id) fields.push(["API key", <span className="font-data text-xs">{r.api_key_id}</span>]);
  if (r.app_id) fields.push(["App", <span className="font-data text-xs">{r.app_id}</span>]);
  if (r.user_id) fields.push(["User", <span className="font-data text-xs">{r.user_id}</span>]);

  return (
    <div className="space-y-4">
      <Link className="text-sm text-primary-deep" to={`/observe/investigate?id=${r.id}`}>Open investigation workspace</Link>
      <dl className="space-y-2">
        {fields.map(([label, value], i) => (
          <div key={label} className="animate-drop-in flex items-baseline gap-3"
            style={{ animationDelay: `${i * 40}ms`, animationFillMode: "both" }}>
            <dt className="w-36 shrink-0 text-xs uppercase tracking-[0.05em] text-ink-faint">{label}</dt>
            <dd className="min-w-0 break-all text-sm text-ink">{value}</dd>
          </div>
        ))}
      </dl>

      {/* the trace handle — both states designed, never a dead link */}
      <div data-testid="trace-handle" className="rounded-(--radius-control) border border-hairline bg-surface/50 p-3 text-xs leading-relaxed">
        {r.trace_id ? (
          <>
            <div className="mb-1 font-data text-[11px] uppercase tracking-[0.05em] text-ink-faint">Trace</div>
            <div className="break-all font-data text-ink">{r.trace_id}</div>
            <p className="mt-1 text-ink-soft">The routing narrative - resolution, rung path, attempts - lives in this request's trace.</p>
          </>
        ) : (
          <p className="text-ink-soft">Tracing was not enabled for this request.</p>
        )}
      </div>
    </div>
  );
}
