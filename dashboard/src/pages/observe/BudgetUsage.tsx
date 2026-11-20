import { PageTitle } from "@/components/workspace/PageTitle";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { PaginatedTable, type Column } from "@/components/hierarchy/PaginatedTable";
import { NameCell } from "@/components/hierarchy/cells";
import { UtilizationBar } from "@/components/hierarchy/UtilizationBar";
import { useAuth } from "@/auth/AuthContext";
import { cn } from "@/lib/utils";
import { drillTo, ops, type OpsEntityType, type OpsFilter, type OpsSort, type OpsSpendRow } from "@/lib/ops";
import { ChevronDown, ChevronRight } from "lucide-react";

/**
 * Observe › Budget usage (Slice 3b) — the flat ops view: spend against effective budget across the estate,
 * one entity type at a time, ranked by utilization or spend. Reads the 3a rollup through
 * {@code GET /admin/ops/spend}; DISPLAY-ONLY. Cross-tenant for an ADMIN (operator), org-scoped for everyone
 * else (the server injects the org filter). A row drills to where that entity's budget is EDITED — the
 * Observe → Control bridge. Named "Budget usage" to sit apart from Analytics' cost view and to pair with
 * Control › Budgets & limits (edit there, watch here).
 */

const TYPES: [OpsEntityType, string][] = [["ORG", "Organizations"], ["APP", "Apps"], ["USER", "Users"], ["KEY", "Keys"]];
const FILTERS: [OpsFilter, string][] = [["all", "All"], ["over", "Over budget"], ["near", "Near budget"], ["uncapped", "Uncapped"]];
const SINGULAR: Record<OpsEntityType, string> = { ORG: "Organization", APP: "App", USER: "User", KEY: "Key" };
const NOUN: Record<OpsEntityType, string> = { ORG: "organizations", APP: "apps", USER: "users", KEY: "keys" };

export default function BudgetUsage() {
  const { me } = useAuth();
  const nav = useNavigate();
  const [type, setType] = useState<OpsEntityType>("KEY");
  const [filter, setFilter] = useState<OpsFilter>("all");
  const [sort, setSort] = useState<OpsSort>("util");
  const [search, setSearch] = useState("");
  const [page, setPage] = useState(0);

  const q = useQuery({
    refetchInterval: 10_000,   // live like BeliefState - the observe cadence
    queryKey: ["ops-spend", { type, filter, sort, search, page }],
    queryFn: () => ops.spend({ entity_type: type, filter, sort, search, page }),
    placeholderData: keepPreviousData,
  });

  const asOf = q.data?.rollup_as_of ?? null;
  const staleWindow = q.data?.rollup_stale_window ?? null;
  const isOperator = me?.role === "ADMIN";

  function pick(t: OpsEntityType) { setType(t); setFilter("all"); setSearch(""); setPage(0); }
  function chip(f: OpsFilter) { setFilter(f); setPage(0); }

  const columns: Column<OpsSpendRow>[] = [
    { key: "name", label: SINGULAR[type], render: (r) => <NameCell name={r.name} id={r.entity_id} /> },
    // the Tenant column is redundant for a single-org viewer, and ORG rows ARE the tenant — show it only when it adds info
    ...(isOperator && type !== "ORG"
      ? [{ key: "tenant", label: "Tenant", render: (r: OpsSpendRow) => <span className="text-[12px] text-ink-soft">{r.org_name ?? "-"}</span> }]
      : []),
    { key: "spend", align: "right" as const,
      label: <SortHead active={sort === "spend"} onClick={() => { setSort("spend"); setPage(0); }}>Spend</SortHead>,
      render: (r) => <span className="font-data text-ink">{money(r.spend_usd)}</span> },
    { key: "util",
      label: <SortHead active={sort === "util"} onClick={() => { setSort("util"); setPage(0); }}>Utilization</SortHead>,
      render: (r) => <UtilizationBar spend={r.spend_usd} effective={r.effective_usd} utilization={r.utilization} /> },
    { key: "drill", label: "", align: "right",
      render: (r) => <span className={cn("text-ink-faint", drillTo(r) ? "opacity-0 group-hover:opacity-100" : "opacity-0")}><ChevronRight aria-hidden className="size-3.5" /></span> },
  ];

  return (
    <div className="mx-auto max-w-[1180px]">
      <div className="mb-1 flex items-center gap-1.5 text-[12.5px] text-ink-faint">
        Observe <span aria-hidden>/</span> <span className="font-medium text-ink">Budget usage</span>
      </div>
      <div className="mb-5 flex items-start justify-between gap-4">
        <div>
          <PageTitle page="budget-usage" className="text-[23px] font-semibold tracking-tight text-ink">Budget usage</PageTitle>
          <p className="mt-1 max-w-[66ch] text-[13.5px] leading-relaxed text-ink-soft">
            Spend against effective budget across the estate - who's over, who's near, who's top. Edit the
            limits in <b className="text-ink">Control / Budgets &amp; limits</b>; watch them here.
            {isOperator ? " Cross-tenant for an operator." : " Scoped to your organization."}
          </p>
        </div>
        <FreshnessChip asOf={asOf} staleWindow={staleWindow} loading={q.isLoading} />
      </div>

      <PaginatedTable
        data={q.data}
        isLoading={q.isLoading || q.isFetching}
        columns={columns}
        rowKey={(r) => r.entity_id}
        onRowClick={(r) => { const to = drillTo(r); if (to) nav(to); }}
        search={search} onSearch={setSearch} searchPlaceholder="Search by id..."
        sort="" onSort={() => {}}
        page={page} onPage={setPage}
        noun={NOUN[type]}
        toolbarStart={
          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex gap-0.5 rounded-[11px] border border-hairline bg-ground p-[3px]">
              {TYPES.map(([k, l]) => (
                <button key={k} onClick={() => pick(k)}
                  className={cn("rounded-lg px-3 py-1.5 text-[12.5px] font-medium transition-colors",
                    type === k ? "bg-primary text-white" : "bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
                  {l}
                </button>
              ))}
            </div>
            <div className="flex flex-wrap gap-1.5">
              {FILTERS.map(([k, l]) => (
                <button key={k} onClick={() => chip(k)}
                  className={cn("rounded-full border px-2.5 py-1 text-[12px] font-medium transition-colors",
                    filter === k ? "border-transparent bg-primary text-white"
                      : "border-hairline bg-ground text-ink-soft hover:bg-surface hover:text-ink")}>
                  {l}
                </button>
              ))}
            </div>
          </div>
        }
        empty={
          <div className="px-6 py-16 text-center">
            <h3 className="text-lg font-semibold text-ink">No spend data yet</h3>
            <p className="mx-auto mt-1.5 max-w-md text-sm leading-relaxed text-ink-soft">
              The rollup runs every minute. Once the first window is aggregated, {NOUN[type]} with activity
              will appear here - ranked by utilization.
            </p>
          </div>
        }
      />
    </div>
  );
}

/** A sort-selector header: picks WHICH column sorts (always descending — the rollup's indexed order). */
function SortHead({ active, onClick, children }: { active: boolean; onClick: () => void; children: React.ReactNode }) {
  return (
    <button onClick={onClick} data-active={active}
      className={cn("inline-flex items-center gap-1 uppercase tracking-[0.06em]",
        active ? "text-ink-soft" : "hover:text-ink-soft")}>
      {children}{active && <ChevronDown aria-hidden className="inline size-3" />}
    </button>
  );
}

/** "as of HH:MM" — the rollup's freshness; " · window of <date>" only when the shown window is stale
 *  (behind the current wall-clock window). A hollow state until the first run. */
function FreshnessChip({ asOf, staleWindow, loading }: { asOf: string | null; staleWindow: string | null; loading: boolean }) {
  const win = staleWindow
    ? ` | window of ${new Date(staleWindow).toLocaleDateString([], { month: "short", day: "numeric" })}`
    : "";
  const label = asOf
    ? "as of " + new Date(asOf).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }) + win
    : loading ? "loading..." : "not yet run";
  return (
    <span className="inline-flex flex-none items-center gap-1.5 whitespace-nowrap rounded-full border border-hairline bg-surface px-2.5 py-1 text-[12px] text-ink-faint">
      <span aria-hidden className={cn("size-1.5 rounded-full", asOf ? "bg-ok" : "bg-ink-faint")} />
      {label}
    </span>
  );
}

function money(usd: number): string {
  const rounded = Math.round(usd * 100) / 100;
  return "$" + (Number.isInteger(rounded) ? rounded.toLocaleString() : rounded.toFixed(2));
}
