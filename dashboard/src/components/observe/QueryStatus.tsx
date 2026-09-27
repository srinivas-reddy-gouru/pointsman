import { Pause, Play, RefreshCw } from "lucide-react";
import { Button } from "@/components/ui/button";

/** Freshness refers to the last successful HTTP fetch, not the source's sample time. */
export function RefreshControls({ updatedAt, fetching, live, onLiveChange, onRefresh, disabled = false }: {
  updatedAt: number; fetching: boolean; live: boolean; disabled?: boolean;
  onLiveChange: (live: boolean) => void; onRefresh: () => void;
}) {
  return <div className="refresh-toolbar flex flex-wrap items-center gap-2 text-xs text-ink-soft">
    <span>{updatedAt ? `Fetched ${new Date(updatedAt).toLocaleTimeString()}` : "No data fetched yet"}</span>
    <span className="text-ink-faint">{live ? "Auto-refresh every 10s" : "Auto-refresh paused"}</span>
    <Button variant="ghost" size="sm" disabled={disabled} onClick={() => onLiveChange(!live)}>
      {live ? <Pause aria-hidden /> : <Play aria-hidden />}{live ? "Pause" : "Resume"}
    </Button>
    <Button variant="outline" size="sm" disabled={disabled || fetching} onClick={onRefresh}>
      <RefreshCw aria-hidden />{fetching ? "Refreshing..." : "Refresh"}
    </Button>
  </div>;
}

export function QueryProblem({ title, stale = false, onRetry }: {
  title: string; stale?: boolean; onRetry: () => void;
}) {
  return <div role="alert" className="my-5 flex flex-wrap items-center justify-between gap-3 rounded-(--radius-card) border border-danger/25 bg-danger/5 p-4">
    <div>
      <p className="text-sm font-medium text-danger">{title}</p>
      <p className="mt-1 text-sm text-ink-soft">{stale ? "Showing the last successful result. It may be out of date." : "Check the connection and try again. No result is available yet."}</p>
    </div>
    <Button variant="outline" size="sm" onClick={onRetry}>Try again</Button>
  </div>;
}

export function QueryLoading({ label }: { label: string }) {
  return <div role="status" aria-busy="true" className="my-6 rounded-(--radius-card) border border-hairline bg-ground p-6 text-sm text-ink-soft"><p>{label}</p><div aria-hidden className="mt-5 grid gap-3 sm:grid-cols-3">{[1, 2, 3].map((n) => <div key={n} className="h-16 animate-pulse rounded-xl bg-surface" />)}</div></div>;
}
