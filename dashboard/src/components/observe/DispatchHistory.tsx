import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useAuth } from "@/auth/AuthContext";
import { observe } from "@/lib/observe";
import { downloadText } from "@/lib/delivery";
import { Button } from "@/components/ui/button";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
export function DispatchHistory({ id }: { id: number }) {
  const { me } = useAuth();
  const [page, setPage] = useState(0);
  const q = useQuery({
    queryKey: ["request-dispatches", id, page, me?.accountId],
    queryFn: () => observe.dispatches(id, page),
    enabled: !!me,
    retry: false,
  });
  if (q.isError)
    return (
      <QueryProblem
        title="Provider attempt evidence is unavailable"
        onRetry={() => void q.refetch()}
      />
    );
  if (!q.data)
    return <QueryLoading label="Reading correlated provider attempts..." />;
  const data = q.data;
  // strictly false: a response without the field (an older gateway) keeps the previous rendering
  const notRecording = data.recording_enabled === false;
  return (
    <section className="collection-toolbar space-y-4">
      <h2 className="font-semibold">Recorded provider attempts</h2>
      <p className="text-xs">
        Joined by the gateway's internal request UUID and organization. Retries
        have separate sequence numbers. Journal delivery can lag; an empty page
        alone does not prove that no send occurred.
      </p>
      {notRecording && (
        <p role="status" data-testid="attempt-recording-off">
          Per-attempt recording is not enabled on this gateway. Provider
          attempts are recorded only with the durable usage journal
          (POINTSMAN_USAGE_JOURNAL_DIRECTORY on a persistent volume), which the
          v1 production profile (docker/docker-compose.v1.yml) turns on; the
          quickstart leaves it off. An empty list here does not mean that no
          provider was called.
        </p>
      )}
      {notRecording && data.items.length === 0 ? null : !data.correlation_available ? (
        <p role="status">
          This legacy ledger row has no internal request UUID. Provider attempts
          cannot be correlated.
        </p>
      ) : (
        <>
          <p className="font-data text-xs break-all">
            Request {data.request_id}
          </p>
          <div className="overflow-x-auto">
            <table className="console-table w-full text-left text-xs">
              <thead>
                <tr>
                  <th>Sequence / rung / try</th>
                  <th>Provider / model</th>
                  <th>Outcome</th>
                  <th>Recorded cost</th>
                  <th>Evidence</th>
                </tr>
              </thead>
              <tbody>
                {data.items.map((d) => (
                  <tr key={d.dispatch_id}>
                    <td>
                      {d.sequence} / {d.rung} / {d.attempt}
                    </td>
                    <td>
                      {d.provider}
                      <span className="block font-data">{d.model}</span>
                    </td>
                    <td>
                      {d.outcome}
                      <span className="block text-ink-faint">
                        HTTP {d.http_status ?? "unrecorded"}
                      </span>
                    </td>
                    <td>
                      {d.outcome === "NOT_SENT"
                        ? "Not sent"
                        : d.cost_usd == null
                          ? "Unrecorded"
                          : `$${Number(d.cost_usd).toFixed(6)}`}
                      <span className="block text-ink-faint">
                        {d.usage_provenance}
                      </span>
                    </td>
                    <td>
                      <details>
                        <summary className="cursor-pointer text-primary-deep">
                          Inspect dispatch
                        </summary>
                        <pre className="max-w-md overflow-auto mt-2 text-[10px]">
                          {JSON.stringify(d, null, 2)}
                        </pre>
                      </details>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {data.items.length === 0 && (
            <p role="status">No dispatch rows returned on this page.</p>
          )}
          <div className="flex flex-wrap gap-3 items-center">
            <Button
              variant="outline"
              disabled={page === 0 || q.isFetching}
              onClick={() => setPage((p) => p - 1)}
            >
              Previous attempts
            </Button>
            <span className="text-xs">Page {page + 1}</span>
            <Button
              variant="outline"
              disabled={!data.has_next || q.isFetching}
              onClick={() => setPage((p) => p + 1)}
            >
              Next attempts
            </Button>
            <Button
              variant="outline"
              disabled={q.isFetching}
              onClick={() =>
                downloadText(
                  `request-${id}-attempts-page-${page + 1}.json`,
                  JSON.stringify(
                    {
                      schema: "pointsman-dispatch-evidence/v1",
                      ledger_id: id,
                      retrieved_at: new Date(q.dataUpdatedAt).toISOString(),
                      ...data,
                    },
                    null,
                    2,
                  ),
                )
              }
            >
              Export this attempt page
            </Button>
          </div>
        </>
      )}
      <Button
        variant="outline"
        disabled={q.isFetching}
        onClick={() => void q.refetch()}
      >
        Refresh attempts
      </Button>
    </section>
  );
}
