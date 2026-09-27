import { useMemo, useState } from "react";
import { Plus, RotateCcw, X } from "lucide-react";
import { cn } from "@/lib/utils";
import type { ConfigEntry, GroupValue } from "@/lib/control";
import { parseGroups, probeableHeaders, type SimRequest } from "@/pages/control/routeSim";
import { EXTERNAL_STRATEGIES, TASK_TYPES, canonicalStrategy } from "@/pages/control/strategyCatalog";
import {
  applyDraft, defaultProbes, diffProbes, isDraftEmpty, probeLabel, rowSeverity, strategyOptions,
  type Draft,
} from "@/pages/control/routeRehearse";

/**
 * Routing > Rehearse - the edit-time consequence view, for a config that has no edit button.
 *
 * <p>The highest-fear edit in the gateway is a routing change: it means editing a file and
 * refreshing a running gateway, and you find out what it did when a customer hits it. This tab
 * lets the change be tried first. Draft it here, and a standing set of probe requests runs
 * through BOTH configurations - as saved, and as drafted - with the rows that move called out.
 * The draft writes nothing anywhere; the page says so before anything else.
 *
 * <p>The severity vocabulary is deliberate: a probe that becomes REFUSED under the draft is
 * "breaks", not "changes" - those are different mornings.
 */
export default function RehearseTab({ entries }: { entries: ConfigEntry[] }) {
  const groups = useMemo(() => parseGroups(entries), [entries]);
  const [draft, setDraft] = useState<Draft>({});
  const [editing, setEditing] = useState<string>(groups[0]?.name ?? "");
  const [probes, setProbes] = useState<SimRequest[]>(() => defaultProbes(entries));
  const [newModel, setNewModel] = useState("");
  const [newHeader, setNewHeader] = useState("");

  const empty = isDraftEmpty(draft);
  const rows = useMemo(
    () => (empty ? null : diffProbes(entries, draft, probes)),
    [entries, draft, probes, empty],
  );
  const moved = rows?.filter((r) => r.changed) ?? [];
  const breaks = rows?.filter((r) => rowSeverity(r) === "breaks") ?? [];

  const group = groups.find((g) => g.name === editing);
  const draftedValue = group
    ? (applyDraft(entries, draft).find((e) => e.key === `pointsman.routing.groups.${editing}`)
        ?.value as GroupValue)
    : null;
  const probeOptions = useMemo(() => {
    const fromConditions = probeableHeaders(groups);
    // An external-classifier group is steered by X-Task-Type whether or not any `when:` tests it,
    // so its hint values are offered as probe headers too (S5).
    const external = groups.some((g) => g.value.strategy != null && EXTERNAL_STRATEGIES.has(canonicalStrategy(g.value.strategy)));
    return external
      ? [...fromConditions, ...TASK_TYPES.filter((t) => !fromConditions.some((c) => c.header === "X-Task-Type" && c.equals === t))
          .map((t) => ({ header: "X-Task-Type", equals: t }))]
      : fromConditions;
  }, [groups]);

  const set = (patch: Partial<Draft[string]>) =>
    setDraft((d) => ({ ...d, [editing]: { ...d[editing], ...patch } }));

  return (
    <div className="space-y-4 pt-4" data-testid="rehearse-tab">
      <div className="flex items-start gap-2.5 rounded-(--radius-control) bg-surface px-3.5 py-3 text-[12.5px] leading-relaxed text-ink-soft">
        <p data-testid="rehearse-honesty">
          <b className="font-medium text-ink">A rehearsal, not an editor.</b> Nothing here writes
          anywhere - routing lives in gateway config, so applying a change still means editing the
          file and restarting the gateway. What this answers first is the question that matters before that
          edit: <b className="font-medium text-ink">which requests would go somewhere else?</b>{" "}
          Probes trace configuration and send nothing.
        </p>
      </div>

      {groups.length === 0 ? (
        <p className="text-[13px] text-ink-soft">
          No groups are configured, so there is nothing to rehearse a change to.
        </p>
      ) : (
        <div className="grid gap-4 lg:grid-cols-[minmax(300px,380px)_1fr]">
          {/* ── the draft ── */}
          <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
            <div className="mb-2 flex items-center justify-between gap-2">
              <h2 className="text-[13px] font-semibold text-ink">Draft a change</h2>
              {!empty && (
                <button type="button" data-testid="rehearse-reset" onClick={() => setDraft({})}
                  className="inline-flex items-center gap-1 text-[11.5px] text-ink-faint transition-colors hover:text-ink">
                  <RotateCcw aria-hidden className="size-3" /> discard draft
                </button>
              )}
            </div>

            <label className="mb-2 block">
              <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">Group</span>
              <select data-testid="rehearse-group" value={editing}
                onChange={(e) => setEditing(e.target.value)}
                className="mt-1 w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
                {groups.map((g) => <option key={g.name} value={g.name}>{g.name}</option>)}
              </select>
            </label>

            {group && draftedValue && (
              <div className="space-y-2.5">
                <label className="block">
                  <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">
                    Strategy <Was now={draftedValue.strategy} saved={group.value.strategy} />
                  </span>
                  <select data-testid="rehearse-strategy"
                    value={draftedValue.strategy ?? ""}
                    onChange={(e) => set({ strategy: e.target.value === "" ? null : e.target.value })}
                    className="mt-1 w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
                    {strategyOptions(draftedValue.strategy).map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                  </select>
                </label>

                <label className="block">
                  <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">
                    Condition (when) <Was now={draftedValue.when} saved={group.value.when} />
                  </span>
                  <input data-testid="rehearse-when"
                    value={draftedValue.when ?? ""}
                    onChange={(e) => set({ when: e.target.value === "" ? null : e.target.value })}
                    placeholder="none - applies to every request that asks for it"
                    className="mt-1 w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[11.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                  <span className="mt-0.5 block text-[10.5px] leading-relaxed text-ink-faint">
                    SpEL, evaluated by the engine. The rehearsal can only check the form{" "}
                    <span className="font-data">#headers['X-Name'] == 'value'</span> - anything else
                    reads "cannot be checked here" in the diff, which is the honest answer.
                  </span>
                </label>

                <div>
                  <span className="text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">Weights</span>
                  <div className="mt-1 space-y-1">
                    {draftedValue.candidates.map((c, i) => (
                      <div key={`${c.provider}-${c.model}`} className="flex items-center gap-2">
                        <span className="flex-1 truncate font-data text-[11.5px] text-ink-soft">
                          {c.provider} / {c.model}
                        </span>
                        <input type="number" min={0} data-testid={`rehearse-weight-${i}`}
                          value={c.weight ?? 1}
                          onChange={(e) => set({
                            weights: {
                              ...draft[editing]?.weights,
                              [i]: Number(e.target.value),
                            },
                          })}
                          className="w-16 rounded-(--radius-control) border border-hairline bg-ground px-2 py-1 text-right font-data text-[11.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                        <Was now={c.weight} saved={group.value.candidates[i]?.weight} />
                      </div>
                    ))}
                  </div>
                  <span className="mt-0.5 block text-[10.5px] text-ink-faint">
                    Weights matter to weighted-random; a priority group reads top to bottom instead.
                  </span>
                </div>
              </div>
            )}
          </section>

          {/* ── the consequences ── */}
          <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
            <h2 className="mb-2 text-[13px] font-semibold text-ink">What would move</h2>

            {empty ? (
              <p className="text-[12.5px] leading-relaxed text-ink-soft" data-testid="rehearse-idle">
                Draft a change on the left and every probe below runs through both configurations -
                as saved, and as drafted. Rows that would go somewhere else are called out; a row
                that would start being refused is called out louder.
              </p>
            ) : (
              <>
                <p className="mb-2 text-[12.5px] text-ink-soft" data-testid="rehearse-summary">
                  {moved.length === 0
                    ? "No probe changes destination under this draft."
                    : <>
                        <b className="font-semibold text-ink">{moved.length} of {rows!.length}</b>{" "}
                        probe{moved.length === 1 ? "" : "s"} would move
                        {breaks.length > 0 && (
                          <span className="text-danger"> - {breaks.length} would start being refused</span>
                        )}.
                      </>}
                </p>
                <div className="overflow-x-auto">
                  <table className="w-full min-w-[540px] border-collapse text-[12px]">
                    <thead>
                      <tr className="text-left text-[10.5px] uppercase tracking-[0.06em] text-ink-faint">
                        <th className="border-b border-hairline px-2 py-1.5 font-medium">Probe</th>
                        <th className="border-b border-hairline px-2 py-1.5 font-medium">Today</th>
                        <th className="border-b border-hairline px-2 py-1.5 font-medium">With your draft</th>
                        <th className="border-b border-hairline px-2 py-1.5 font-medium" />
                      </tr>
                    </thead>
                    <tbody>
                      {rows!.map((r, i) => {
                        const sev = rowSeverity(r);
                        return (
                          <tr key={i} data-testid={`rehearse-row-${i}`}
                            className={cn(sev === "breaks" && "bg-danger/[0.04]",
                              sev === "changes" && "bg-warn/[0.05]")}>
                            <td className="border-b border-hairline px-2 py-1.5 font-data text-[11.5px] text-ink">
                              {probeLabel(r.probe)}
                            </td>
                            <td className="border-b border-hairline px-2 py-1.5 text-ink-soft">{r.before.text}</td>
                            <td className={cn("border-b border-hairline px-2 py-1.5",
                              sev === "breaks" ? "text-danger" : "text-ink-soft")}>
                              {r.after.text}
                            </td>
                            <td className="border-b border-hairline px-2 py-1.5">
                              {sev === "breaks" ? <span className="rounded-full bg-danger/10 px-1.5 py-0.5 text-[10px] font-medium text-danger">breaks</span>
                                : sev === "changes" ? <span className="rounded-full bg-warn/12 px-1.5 py-0.5 text-[10px] font-medium text-[#9a6516]">changes</span>
                                : <span className="text-[10px] text-ink-faint">unchanged</span>}
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              </>
            )}

            {/* ── the probe set ── */}
            <div className="mt-3 border-t border-hairline pt-3">
              <div className="mb-1.5 text-[11px] font-medium uppercase tracking-[0.07em] text-ink-faint">
                The probe set - stand-ins for your real traffic, yours to edit
              </div>
              <ul className="mb-2 space-y-1">
                {probes.map((p, i) => (
                  <li key={i} className="flex items-center gap-2 text-[11.5px]">
                    <span className="font-data text-ink-soft">{probeLabel(p)}</span>
                    <button type="button" aria-label={`remove probe ${probeLabel(p)}`}
                      onClick={() => setProbes((ps) => ps.filter((_, j) => j !== i))}
                      className="text-ink-faint transition-colors hover:text-danger">
                      <X aria-hidden className="size-3" />
                    </button>
                  </li>
                ))}
              </ul>
              <div className="flex flex-wrap items-center gap-2">
                <input data-testid="rehearse-new-model" value={newModel}
                  onChange={(e) => setNewModel(e.target.value)}
                  placeholder="model or group name"
                  className="w-44 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1 font-data text-[11.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                <select data-testid="rehearse-new-header" value={newHeader}
                  onChange={(e) => setNewHeader(e.target.value)}
                  className="rounded-(--radius-control) border border-hairline bg-ground px-2 py-1 text-[11.5px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
                  <option value="">no header</option>
                  {probeOptions.map((o) => (
                    <option key={`${o.header}=${o.equals}`} value={`${o.header}=${o.equals}`}>
                      {o.header}: {o.equals}
                    </option>
                  ))}
                </select>
                <button type="button" data-testid="rehearse-add-probe"
                  onClick={() => {
                    const [h, v] = newHeader.split("=");
                    setProbes((ps) => [...ps, {
                      model: newModel.trim(),
                      headers: newHeader ? { [h]: v } : {},
                    }]);
                    setNewModel("");
                  }}
                  className="inline-flex items-center gap-1 rounded-(--radius-control) border border-hairline px-2.5 py-1 text-[11.5px] text-ink-soft transition-colors hover:bg-surface hover:text-ink">
                  <Plus aria-hidden className="size-3" /> add probe
                </button>
              </div>
            </div>
          </section>
        </div>
      )}
    </div>
  );
}

/** The saved value, shown beside a drafted one - so the edit is always legible as a change. */
function Was({ now, saved }: { now: unknown; saved: unknown }) {
  if (now === saved || (now == null && saved == null)) return null;
  return (
    <span className="ml-1 rounded bg-warn/12 px-1 py-px font-data text-[9.5px] font-medium normal-case tracking-normal text-[#9a6516]">
      was {saved == null || saved === "" ? "unset" : String(saved)}
    </span>
  );
}
