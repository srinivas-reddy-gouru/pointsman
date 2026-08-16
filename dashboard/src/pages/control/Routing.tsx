import { useQuery } from "@tanstack/react-query";
import { control, type ConfigEntry, type GroupValue } from "@/lib/control";
import { ConfigCard, MutabilityBadge } from "@/components/control/ConfigEntry";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";

/**
 * Control › Routing — the honest read surface (P5a). The headline is the thing the operator
 * most needs to SEE: the model groups (strategy, candidates, weights, when) exactly as the
 * engine runs them. Everything renders as values with badges — routing config is boot/
 * refreshable today; editing arrives only when it becomes DB-truth (the P5-flagship phase).
 */
export default function ControlRouting() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const entries = q.data.routing;

  const strategy = entries.find((e) => e.key === "pointsman.routing.default-strategy");
  const groups = entries.filter((e) => e.key.startsWith("pointsman.routing.groups."));
  const rest = entries.filter((e) => e !== strategy && !groups.includes(e));

  return (
    <div className="space-y-5">
      <header>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Routing</h1>
        <p className="mt-1 max-w-2xl text-sm text-ink-soft">
          How a request becomes a model call: groups route by strategy over weighted candidates;
          the fallback ladder catches failures. This page shows the engine's live configuration —
          values and provenance, exactly as loaded.
        </p>
      </header>

      {/* the headline: the default strategy + the groups, as the engine runs them */}
      <div className="flex items-center gap-3 rounded-(--radius-card) border border-hairline bg-ground px-4 py-3 shadow-(--shadow-card)">
        <span className="text-[11px] font-semibold uppercase tracking-[0.08em] text-ink-faint">Default strategy</span>
        <span className="font-data text-sm font-semibold text-ink">{String(strategy?.value ?? "weighted-random")}</span>
        {strategy && <MutabilityBadge mutability={strategy.mutability} />}
      </div>

      <ConfigCard title={`Model groups (${groups.length})`}>
        {groups.length === 0 ? (
          <p className="px-4 py-6 text-sm text-ink-soft">
            No groups configured — requests route by their concrete model's registry row.
          </p>
        ) : (
          <RegistryTable head={
            <><Th>Group</Th><Th>Strategy</Th><Th>Candidates</Th><Th>When</Th><Th>Learned</Th></>
          }>
            {groups.map((g) => <GroupRow key={g.key} entry={g} />)}
          </RegistryTable>
        )}
      </ConfigCard>

      <ConfigCard title="Fallback, resolution & bandit" entries={rest} />
    </div>
  );
}

function GroupRow({ entry }: { entry: ConfigEntry }) {
  const g = entry.value as GroupValue;
  const name = entry.key.replace("pointsman.routing.groups.", "");
  return (
    <tr>
      <Td>
        <span className="text-[13px] font-medium text-ink">{name}</span>
        {g.description && <span className="mt-px block text-[11px] text-ink-faint">{g.description}</span>}
      </Td>
      <Td><span className="font-data text-xs text-ink">{g.strategy ?? "—"}</span></Td>
      <Td>
        <div className="space-y-0.5">
          {g.candidates.map((c) => (
            <div key={`${c.provider}/${c.model}`} className="font-data text-xs text-ink-soft">
              {c.provider} / {c.model}{c.weight != null && <span className="text-ink-faint"> · w{c.weight}</span>}
            </div>
          ))}
        </div>
      </Td>
      <Td>{g.when
        ? <code className="font-data text-[11px] text-ink-soft">{g.when}</code>
        : <span className="text-xs text-ink-faint">always</span>}</Td>
      <Td><span className="font-data text-xs">{g.learned_weights ? "on" : "off"}</span></Td>
    </tr>
  );
}
