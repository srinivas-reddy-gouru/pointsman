import { Dialog, DialogContent, DialogTitle } from "@/components/ui/dialog";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { AlertTriangle, CircleDot, CircleSlash, Hourglass } from "lucide-react";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { Banner } from "@/components/observe/banners";
import { RewardCell, ProvenanceChip } from "@/components/observe/reward";
import { DecisionDetail } from "@/components/observe/DecisionDetail";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import { decisions, type Decision, type Provenance } from "@/lib/decisions";

/**
 * Observe › Learning (P6a) — the decision feed: one row per bandit-routed decision, newest first, with the
 * belief + reward one click deep. Reads {@code GET /admin/ops/decisions}; DISPLAY-ONLY. Cross-tenant for an
 * ADMIN (operator, incl. static-strategy rows), org-scoped for everyone else (the server injects the filter).
 * A tenant on a static strategy sees the designed empty state — there is nothing to LEARN from yet, and the
 * page says so rather than showing an empty table that reads like a bug.
 */

const FILTERS: [Provenance | "all", string][] = [
  ["all", "All"],
  ["posterior", "Exploit"],
  ["exploration_floor", "Explore"],
  ["uniform_prior", "Cold-start"],
  ["cost", "Lowest cost"],
];

export default function Learning() {
  const { me } = useAuth();
  const [prov, setProv] = useState<Provenance | "all">("all");
  const [page, setPage] = useState(0);
  const [open, setOpen] = useState<Decision | null>(null);

  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["decisions",me?.accountId,me?.orgId,{ prov, page }],
    queryFn: () => decisions.list({ provenance: prov === "all" ? undefined : prov, page }),
    placeholderData: keepPreviousData,
  });

  const detail=useQuery({queryKey:["decision-detail",me?.accountId,open?.decision_id],queryFn:()=>decisions.detail(open!.decision_id),enabled:!!open});

  const isOperator = me?.role === "ADMIN";
  const disc = q.data?.disclosures;
  const empty = !q.isLoading && (q.data?.total_items ?? 0) === 0 && prov === "all";

  const columns: Column<Decision>[] = [
    { key: "ts", label: "Time",
      render: (d) => <span className="font-data text-[12px] text-ink-faint">{time(d.ts)}</span> },
    { key: "task", label: "Task",
      render: (d) => <span className="inline-flex rounded-md bg-surface px-2 py-0.5 text-[11.5px] text-ink-soft">{d.task_type ?? "-"}</span> },
    { key: "chosen", label: "Model",
      // The honest cell: when a rule elimination or failure re-routed, the arm that SERVED is
      // the row's traffic truth; the sampler's pick stays visible beside it rather than being
      // silently rewritten (or worse, silently kept as if it had served).
      render: (d) => d.served_arm && d.served_arm !== d.action
        ? <span className="font-data text-[13px] text-ink">{d.served_arm}
            <span className="text-[11px] text-ink-faint"> picked {d.action}</span></span>
        : <span className="font-data text-[13px] text-ink">{d.action}</span> },
    { key: "cands", label: "Cands",
      render: (d) => <span className="text-[11.5px] text-ink-faint">{d.candidate_count != null ? `from ${d.candidate_count}` : "-"}</span> },
    { key: "prov", label: "Provenance", render: (d) => <ProvenanceChip provenance={d.provenance} /> },
    { key: "reward", label: "Reward", align: "right",
      render: (d) => <RewardCell reward={d.reward} settled={d.reward_at != null} /> },
  ];

  if (q.isError) return <QueryProblem title="Could not load learning" onRetry={() => void q.refetch()} />;
  if (q.isLoading) return <QueryLoading label="Loading learning..." />;

  return (
    <div className="mx-auto max-w-[1080px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Learning</span>
      </div>
      <div className="mb-4">
        <PageTitle page="learning" className="text-[23px] font-semibold tracking-tight text-ink">Learning</PageTitle>
        <p className="mt-1 max-w-[68ch] text-[13.5px] leading-relaxed text-ink-soft">
          Every bandit-routed decision - what the router believed, which model it drew, and how the outcome
          scored. Click a row for the two whys: the belief snapshot and the reward breakdown.
          {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
        </p>
      </div>

      {disc && !empty && <Disclosures sampleRate={disc.sample_rate} dropped={disc.dropped_total} />}

      {empty ? (
        <EmptyState isOperator={isOperator} />
      ) : (
        <PaginatedTable
          data={q.data}
          isLoading={q.isLoading || q.isFetching}
          columns={columns}
          rowKey={(d) => d.decision_id}
          onRowClick={(d) => setOpen(d)}
          search="" onSearch={() => {}} searchPlaceholder=""
          sort="" onSort={() => {}}
          page={page} onPage={setPage}
          noun="decisions"
          toolbarStart={
            <div className="flex flex-wrap gap-1.5">
              {FILTERS.map(([k, l]) => (
                <button key={k} onClick={() => { setProv(k); setPage(0); }}
                  className={cn("rounded-full border px-2.5 py-1 text-[12px] font-medium transition-colors",
                    prov === k ? "border-transparent bg-primary text-white"
                      : "border-hairline bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
                  {l}
                </button>
              ))}
            </div>
          }
          empty={
            <div className="px-6 py-16 text-center">
              <h3 className="text-lg font-semibold text-ink">No decisions match this filter</h3>
              <p className="mx-auto mt-1.5 max-w-md text-sm leading-relaxed text-ink-soft">
                Clear the provenance filter to see the full feed.
              </p>
            </div>
          }
        />
      )}

      {open&&(detail.isPending||detail.isError)?<Dialog open onOpenChange={o=>{if(!o)setOpen(null);}}><DialogContent><DialogTitle>Decision detail</DialogTitle>{detail.isError?<QueryProblem title="Could not read this decision" onRetry={()=>void detail.refetch()}/>:<QueryLoading label="Reading the recorded decision..."/>}</DialogContent></Dialog>:<DecisionDetail decision={open?detail.data??null:null} onClose={()=>setOpen(null)}/> }
    </div>
  );
}

/** The honesty banners: a sampled feed and a drop count can never masquerade as complete (Ruling C). */
function Disclosures({ sampleRate, dropped }: { sampleRate: number; dropped: number }) {
  const sampled = sampleRate < 1;
  if (!sampled && dropped === 0) return null;
  return (
    <div className="mb-3 flex flex-wrap gap-2">
      {sampled && (
        <Banner tone="warn" icon={<CircleDot className="size-3.5" />}>
          {Math.round(sampleRate * 100)}% sample | counts are estimates
        </Banner>
      )}
      {dropped > 0 && (
        <Banner tone="danger" icon={<AlertTriangle className="size-3.5" />}>
          {dropped.toLocaleString()} decision{dropped === 1 ? "" : "s"} dropped since boot (queue overflow)
        </Banner>
      )}
      <Banner tone="mute" icon={<Hourglass className="size-3.5" />}>
        late rewards land asynchronously; pending rows fill in
      </Banner>
    </div>
  );
}

// Banner extracted to components/observe/banners.tsx (P6c reuses the same disclosure vocabulary).

/** The designed static-strategy empty state — "nothing to learn from yet", not an empty table. */
function EmptyState({ isOperator }: { isOperator: boolean }) {
  return (
    <div className="rounded-(--radius-card) border border-hairline bg-surface px-6 py-16 text-center">
      <CircleSlash aria-hidden className="mx-auto size-5 text-ink-faint" />
      <h3 className="mt-2 text-lg font-semibold text-ink">Nothing to learn from yet</h3>
      <p className="mx-auto mt-1.5 max-w-md text-[13px] leading-relaxed text-ink-soft">
        {isOperator
          ? "No bandit-routed decisions have been logged. This view covers learning-routed traffic - switch a route to a bandit strategy to populate it."
          : "Your traffic uses a static strategy, so there are no bandit-routed decisions to show. This view covers learning-routed traffic - switch a route to a bandit strategy to populate it."}
      </p>
    </div>
  );
}

function time(iso: string): string {
  return new Date(iso).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
}
