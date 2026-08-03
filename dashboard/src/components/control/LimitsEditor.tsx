import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { control } from "@/lib/control";
import { orgs } from "@/lib/orgs";
import { hierarchy, type EffectiveLimits, type LimitLevel, type MetricView, type NodeLimits } from "@/lib/hierarchy";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { RulesSection } from "@/components/control/RulesSection";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Button } from "@/components/ui/button";

/**
 * Slice 2b — the ONE limit editor, mounted at every level of the drill (org / app / user / key) and on
 * Control ▸ Budgets. It is the P5a five-field editor, generalized:
 *  · prefilled values AND the inline per-field caps both come from the node's effective-read — one server
 *    source, never a client recomputation (M-CAP-FROM-SERVER). A metric with no ceiling shows no cap.
 *  · a value above its ceiling shows a soft hint but does NOT block submit — the server's 400 (naming the
 *    binding ancestor) is the authority, anchored under the offending field (M-REJECT-SURFACED).
 *  · budget_window is display-only (the engine-global window badge) and is NEVER sent on save — the API
 *    rejects it (V21); the key level omits the badge entirely (a key has no window column).
 */

type Metric = { key: keyof EffectiveLimits; label: string; field: keyof NodeLimits; money: boolean; token: string };
const METRICS: Metric[] = [
  { key: "rpm", label: "RPM limit", field: "rpm_limit", money: false, token: "rpm" },
  { key: "tpm", label: "TPM limit", field: "tpm_limit", money: false, token: "tpm" },
  { key: "budget_usd", label: "Budget (USD)", field: "max_budget", money: true, token: "budget" },
  { key: "concurrency", label: "Concurrency", field: "concurrency_limit", money: false, token: "concurrency" },
];

const fmt = (v: number, money: boolean) => (money ? `$${v}` : v.toLocaleString());

/** ms → a compact human window ("resets every 24h" / "…7d"). */
function windowLabel(ms: number | null): string {
  if (ms == null) return "the engine-global window";
  const h = ms / 3_600_000;
  if (h % 24 === 0) return `resets every ${h / 24}d`;
  return `resets every ${h}h`;
}

export function LimitsEditor({ level, id, name, onClose, onSaved }: {
  level: LimitLevel; id: string; name: string;
  onClose: () => void; onSaved?: () => void;
}) {
  const effQ = useQuery({ queryKey: ["effective-limits", level, id], queryFn: () => hierarchy.effectiveLimits(level, id) });
  // The enforced (global) window for the read-only badge — from the P5a effective config. Not needed at key level.
  const cfgQ = useQuery({ queryKey: ["control-effective"], queryFn: control.effective, enabled: level !== "key" });
  const windowMs = cfgQ.data?.budgets.find((e) => e.key === "illg.ratelimit.budget-window-millis")?.value as number | undefined;

  // The rules section reads through the door, which exists at the two group scopes; user and
  // key levels keep the compact dialog they had.
  const hasRules = level === "org" || level === "app";
  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className={hasRules ? "max-w-xl" : "max-w-md"}>
        <DialogHeader><DialogTitle>Limits — {name}</DialogTitle></DialogHeader>
        {effQ.isLoading || !effQ.data
          ? <div className="h-52" aria-busy="true" />
          : <LimitsForm level={level} id={id} eff={effQ.data} windowMs={windowMs ?? null}
              onClose={onClose} onSaved={onSaved} />}
        {hasRules && <RulesSection level={level} id={id} />}
      </DialogContent>
    </Dialog>
  );
}

function LimitsForm({ level, id, eff, windowMs, onClose, onSaved }: {
  level: LimitLevel; id: string; eff: EffectiveLimits; windowMs: number | null;
  onClose: () => void; onSaved?: () => void;
}) {
  const qc = useQueryClient();
  const init = (m: MetricView) => (m.set == null ? "" : String(m.set));
  const [vals, setVals] = useState<Record<string, string>>({
    rpm_limit: init(eff.rpm), tpm_limit: init(eff.tpm),
    max_budget: init(eff.budget_usd), concurrency_limit: init(eff.concurrency),
  });

  const save = useMutation({
    mutationFn: () => {
      const mags = {
        rpm_limit: num(vals.rpm_limit), tpm_limit: num(vals.tpm_limit),
        max_budget: num(vals.max_budget), concurrency_limit: num(vals.concurrency_limit),
      };
      // V21: budget_window is never sent — the API rejects it (the engine window is global), and the
      // stored column is preserved by NOT being touched (which retires 2b's silent-nulling concern).
      if (level === "org") {
        return orgs.updateLimits(id, mags);
      }
      return hierarchy.updateLimits(level, id, mags);
    },
    onSuccess: () => {
      // refresh the row lists (the set/effective column) + this node's effective read
      qc.invalidateQueries({ queryKey: ["hier-apps"] });
      qc.invalidateQueries({ queryKey: ["hier-users"] });
      qc.invalidateQueries({ queryKey: ["hier-keys"] });
      qc.invalidateQueries({ queryKey: ["orgs"] });
      qc.invalidateQueries({ queryKey: ["effective-limits", level, id] });
      onSaved?.();
      onClose();
    },
  });

  // The server's 400 names the offending metric — anchor the message under that field; else form-level.
  const errMsg = save.isError ? (save.error as Error).message : null;
  const errField = errMsg ? METRICS.find((m) => errMsg.toLowerCase().includes(m.token)) : undefined;

  return (
    <>
      <p className="text-[12.5px] text-ink-soft">
        Blank means inherit the parent. A child limit can’t exceed its parent’s effective ceiling —
        the server enforces it.
      </p>
      <div className="grid grid-cols-2 gap-3">
        {METRICS.map((m) => {
          const view = eff[m.key];
          const raw = vals[m.field];
          const over = raw.trim() !== "" && view.ceiling != null && Number(raw) > view.ceiling;
          const anchored = errField?.field === m.field ? errMsg : null;
          return (
            <div key={m.field} className="space-y-1.5">
              <Label htmlFor={`le-${m.field}`}>{m.label}</Label>
              <Input id={`le-${m.field}`} inputMode="numeric" placeholder="uncapped"
                value={raw} onChange={(e) => setVals((v) => ({ ...v, [m.field]: e.target.value }))}
                aria-invalid={anchored ? true : undefined}
                className={anchored ? "border-danger" : over ? "border-warn" : undefined} />
              {view.ceiling != null ? (
                <p className={"font-data text-[11px] " + (over ? "text-[#9a6516]" : "text-ink-faint")}>
                  {over
                    ? `above the ${fmt(view.ceiling, m.money)} ${view.ceiling_source ?? "parent"} ceiling`
                    : `≤ ${fmt(view.ceiling, m.money)} (${view.ceiling_source})`}
                </p>
              ) : (
                <p className="font-data text-[11px] text-ink-faint">no cap</p>
              )}
              {anchored && <p className="text-[11.5px] font-medium text-danger">{anchored}</p>}
            </div>
          );
        })}

        {/* budget_window: display-only badge showing the GLOBAL window (V21: never sent, API rejects it). */}
        {level !== "key" && (
          <div className="col-span-2 flex items-center justify-between gap-2 rounded-control border border-dashed border-hairline bg-surface px-3 py-2.5">
            <div>
              <div className="text-[12px] font-medium text-ink-soft">Budget window</div>
              <div className="font-data text-[12px] text-ink">{windowLabel(windowMs)}</div>
            </div>
            <span data-testid="window-readonly"
              className="whitespace-nowrap rounded-full border border-hairline bg-ground px-2 py-0.5 text-[10px] font-semibold text-ink-faint"
              title="The per-entity window isn’t enforced yet — the engine-global window applies.">
              engine-global window applies · read-only
            </span>
          </div>
        )}
      </div>

      {/* form-level fallback: a 400 whose message didn't map to a field still surfaces (never swallowed) */}
      {errMsg && !errField && <p className="text-[12.5px] font-medium text-danger">{errMsg}</p>}

      <div className="flex justify-end gap-2 pt-1">
        <Button variant="outline" onClick={onClose}>Cancel</Button>
        <Button data-testid="save-limits" onClick={() => save.mutate()} disabled={save.isPending}>
          {save.isPending ? "Saving…" : "Save limits"}
        </Button>
      </div>
    </>
  );
}

function num(s: string): number | null {
  const t = s.trim();
  return t === "" ? null : Number(t);
}
