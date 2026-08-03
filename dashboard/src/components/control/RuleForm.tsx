import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { rules, type LimitRule, type RuleWrite } from "@/lib/rules";
import { models } from "@/lib/registry";
import { ApiError } from "@/lib/api";
import type { LimitLevel } from "@/lib/hierarchy";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Button } from "@/components/ui/button";

/**
 * THE CLAUSE FORM - the sentence's own clauses as labels: Governs, Counts, Per, Up to, Then.
 * Nothing in it is free text, because the vocabulary is closed by design; the model values come
 * from the registry, which closes them too. THE DISCIPLINE THAT MATTERS MOST: the record's
 * construction refusals are made UNWRITABLE here rather than reported after the fact -
 *  - Governs offers only the attributes a request actually carries (the model, today; an
 *    endpoint option would let someone write an honest rule that never matches);
 *  - spend meters over calendar periods only (a rolling-window cost rule would never track),
 *    which is also why "slow down" cannot be offered for spend - a budget has no refill until
 *    its boundary;
 *  - "stop the session" demands its duration and "fall back" its target before save enables;
 *  - "each agent session" writes counting by CREDENTIAL AND SESSION, never session alone -
 *    caller-chosen values collide, and a bare session rule at a shared scope would pool
 *    strangers' counters. The friendly label writes the honest shape.
 *
 * Editing locks the shape (the door refuses shape changes; the form makes them unwritable):
 * only the number and the action's own fields stay editable. An action change is the door's
 * create-and-delete steer, so the form never offers it.
 */

type Governs = "scope" | "model";
type Counts = "requests" | "tokens" | "cost";
type Per = "scope" | "principal" | "credential" | "session";
type Period = "minute" | "day" | "week" | "month";
type Then = "block" | "warn" | "throttle" | "degrade" | "halt_session";

const PER_COUNT_BY: Record<Per, string[]> = {
  scope: [],
  principal: ["principal"],
  credential: ["credential"],
  session: ["credential", "session"],   // the hidden honest shape
};

function windowOf(period: Period): RuleWrite["window"] {
  if (period === "minute") return { kind: "rolling", count: 1, unit: "minute" };
  return {
    kind: "calendar", count: 1, unit: period,
    anchor_zone: "UTC", anchor_reset_time: "00:00",
    anchor_day: period === "day" ? null : 1,
  };
}

function periodOf(r: LimitRule): Period {
  return r.window.kind === "rolling" ? "minute" : (r.window.unit as Period);
}

const THEN_LABEL: Record<Then, string> = {
  block: "refuse", warn: "warn only", throttle: "slow down",
  degrade: "fall back to a model", halt_session: "stop the session",
};

export function RuleForm({ level, id, existing, onDone, onSteer }: {
  level: LimitLevel; id: string;
  /** Present = edit mode: the shape is locked, only the number and action fields live. */
  existing?: LimitRule;
  onDone: () => void;
  /** A same-shape create is a steer, not an error: the door names the existing rule. */
  onSteer?: (ruleId: string) => void;
}) {
  const qc = useQueryClient();
  const modelsQ = useQuery({ queryKey: ["registry-models"], queryFn: models.list });
  const modelIds = (modelsQ.data ?? []).map((m) => m.model_id);

  const [governs, setGoverns] = useState<Governs>(existing?.applies_when["model"] ? "model" : "scope");
  const [governsModel, setGovernsModel] = useState(existing?.applies_when["model"] ?? "");
  const [counts, setCounts] = useState<Counts>((existing?.amount as Counts) ?? "cost");
  const [per, setPer] = useState<Per>(
    existing?.count_by.includes("session") ? "session"
      : existing?.count_by.includes("principal") ? "principal"
      : existing?.count_by.includes("credential") ? "credential" : "scope");
  const [period, setPeriod] = useState<Period>(existing ? periodOf(existing) : "month");
  const [upTo, setUpTo] = useState(existing ? String(existing.budget) : "");
  const [then, setThen] = useState<Then>((existing?.action as Then) ?? "block");
  const [degradeTo, setDegradeTo] = useState(existing?.degrade_to ?? "");
  const [haltMinutes, setHaltMinutes] = useState(
    existing?.action_duration_seconds ? String(existing.action_duration_seconds / 60) : "");
  const editing = existing != null;

  // spend meters over calendar periods only; requests and tokens over the rolling minute
  const periods: Period[] = counts === "cost" ? ["day", "week", "month"] : ["minute"];
  const effectivePeriod: Period = periods.includes(period) ? period : periods[0];
  // "slow down" is structurally unavailable for spend: every spend period is a calendar one,
  // and a budget has no refill until its boundary
  const thenOptions: Then[] = (["warn", "throttle", "degrade", "block", "halt_session"] as Then[])
    .filter((t) => !(t === "throttle" && counts === "cost"));

  const valid = Number(upTo) > 0
    && (governs === "scope" || governsModel !== "")
    && (then !== "degrade" || degradeTo !== "")
    && (then !== "halt_session" || Number(haltMinutes) > 0);

  const save = useMutation({
    mutationFn: () => {
      const body: RuleWrite = {
        applies_when: governs === "model" ? { model: governsModel } : {},
        count_by: PER_COUNT_BY[per],
        amount: counts,
        budget: Number(upTo),
        window: windowOf(effectivePeriod),
        action: then,
        action_duration_seconds: then === "halt_session" ? Number(haltMinutes) * 60 : null,
        degrade_to: then === "degrade" ? degradeTo : null,
      };
      return editing
        ? rules.update(level, id, existing.id, body)
        : rules.create(level, id, body);
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["limit-rules", level, id] });
      onDone();
    },
    onError: (e: Error) => {
      // the 409's steer: the door names the existing rule - take the user there
      if (e instanceof ApiError && e.status === 409 && onSteer) {
        const m = e.message.match(/rule ([0-9a-f-]{36})/);
        if (m) onSteer(m[1]);
      }
    },
  });

  const errMsg = save.isError
    && !(save.error instanceof ApiError && (save.error as ApiError).status === 409)
    ? (save.error as Error).message : null;

  const sel = "w-full rounded-control border border-hairline bg-surface px-2 py-1.5 text-[12.5px]";
  return (
    <div className="space-y-2.5 rounded-control border border-hairline bg-surface p-3"
      data-testid="rule-form">
      <div className="grid grid-cols-2 gap-2.5">
        <div className="space-y-1">
          <Label htmlFor="rf-governs">Governs</Label>
          {editing ? (
            <p className="text-[12.5px] text-ink-soft" data-testid="rf-governs-locked">
              {existing.applies_when["model"] ? `traffic to ${existing.applies_when["model"]}` : "everything here"}
            </p>
          ) : (
            <>
              {/* only the attributes a request actually carries: the model, today */}
              <select id="rf-governs" className={sel} value={governs}
                onChange={(e) => setGoverns(e.target.value as Governs)}>
                <option value="scope">everything here</option>
                <option value="model">traffic to a model</option>
              </select>
              {governs === "model" && (
                <select aria-label="Governed model" className={sel} value={governsModel}
                  onChange={(e) => setGovernsModel(e.target.value)}>
                  <option value="">choose a model</option>
                  {modelIds.map((m) => <option key={m} value={m}>{m}</option>)}
                </select>
              )}
            </>
          )}
        </div>
        <div className="space-y-1">
          <Label htmlFor="rf-counts">Counts</Label>
          {editing ? (
            <p className="text-[12.5px] text-ink-soft">{counts === "cost" ? "spend" : counts}</p>
          ) : (
            <select id="rf-counts" className={sel} value={counts}
              onChange={(e) => setCounts(e.target.value as Counts)}>
              <option value="requests">requests</option>
              <option value="tokens">tokens</option>
              <option value="cost">spend</option>
            </select>
          )}
        </div>
        <div className="space-y-1">
          <Label htmlFor="rf-per">Per</Label>
          {editing ? (
            <p className="text-[12.5px] text-ink-soft">{per === "session" ? "each agent session" : per === "scope" ? "everyone at this scope" : `each ${per === "principal" ? "person" : "key"}`}</p>
          ) : (
            <select id="rf-per" className={sel} value={per}
              onChange={(e) => setPer(e.target.value as Per)}>
              <option value="scope">everyone at this scope</option>
              <option value="principal">each person</option>
              <option value="credential">each key</option>
              <option value="session">each agent session</option>
            </select>
          )}
        </div>
        <div className="space-y-1">
          <Label htmlFor="rf-upto">Up to</Label>
          <div className="flex items-center gap-1.5">
            <Input id="rf-upto" inputMode="numeric" className="w-24" value={upTo}
              onChange={(e) => setUpTo(e.target.value)} />
            {editing ? (
              <span className="text-[12.5px] text-ink-soft">per {effectivePeriod}</span>
            ) : (
              <select aria-label="Period" className={sel} value={effectivePeriod}
                onChange={(e) => setPeriod(e.target.value as Period)}>
                {periods.map((p) => (
                  <option key={p} value={p}>per {p === "minute" ? "minute" : `calendar ${p}`}</option>
                ))}
              </select>
            )}
          </div>
        </div>
        <div className="col-span-2 space-y-1">
          <Label htmlFor="rf-then">Then</Label>
          {editing ? (
            <p className="text-[12.5px] text-ink-soft">{THEN_LABEL[then]}</p>
          ) : (
            <select id="rf-then" className={sel} value={then}
              onChange={(e) => setThen(e.target.value as Then)}>
              {thenOptions.map((t) => <option key={t} value={t}>{THEN_LABEL[t]}</option>)}
            </select>
          )}
          {then === "degrade" && (
            <select aria-label="Fallback model" className={sel} value={degradeTo}
              onChange={(e) => setDegradeTo(e.target.value)}>
              <option value="">choose the fallback model</option>
              {modelIds.filter((m) => governs !== "model" || m !== governsModel)
                .map((m) => <option key={m} value={m}>{m}</option>)}
            </select>
          )}
          {then === "halt_session" && (
            <div className="flex items-center gap-1.5">
              <Input aria-label="Halt minutes" inputMode="numeric" className="w-24"
                value={haltMinutes} onChange={(e) => setHaltMinutes(e.target.value)} />
              <span className="text-[12px] text-ink-soft">minutes stopped</span>
            </div>
          )}
        </div>
      </div>
      {errMsg && <p className="text-[11.5px] font-medium text-danger">{errMsg}</p>}
      <div className="flex justify-end gap-2">
        <Button variant="ghost" size="sm" onClick={onDone}>Cancel</Button>
        <Button size="sm" disabled={!valid || save.isPending} onClick={() => save.mutate()}>
          {editing ? "Save" : "Add rule"}
        </Button>
      </div>
    </div>
  );
}
