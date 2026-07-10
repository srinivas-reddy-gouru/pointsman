import { useMemo, useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Switch } from "@/components/ui/switch";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { models, type Model } from "@/lib/registry";
import { ApiError } from "@/lib/api";
import {
  type ModelDraft, validateLifecycle, draftToRequest, emptyModelDraft, fromModel,
  patternMatches, dailyCostEstimate,
} from "@/pages/connect/modelLifecycle";

/**
 * The model create/edit form (working treatment): provider select, id +
 * aliases, prices with a live daily-cost preview, routing patterns with a live
 * "does X match?" tester, lifecycle controls enforced client-side (REQ-REG).
 */
export function ModelForm({
  initial,
  editing,
  providerNames,
  onDone,
}: {
  initial: ModelDraft;
  editing?: Model;
  providerNames: string[];
  onDone: () => void;
}) {
  const qc = useQueryClient();
  const [draft, setDraft] = useState<ModelDraft>(initial);
  const [tester, setTester] = useState("gpt-4o");
  const [submitted, setSubmitted] = useState(false);

  const editingNonActive = !!editing && (editing.lifecycle ?? "ACTIVE") !== "ACTIVE";
  const validation = useMemo(() => validateLifecycle(draft, editingNonActive), [draft, editingNonActive]);

  const cost = dailyCostEstimate(
    draft.input_per1k ? Number(draft.input_per1k) : null,
    draft.output_per1k ? Number(draft.output_per1k) : null,
  );
  const patterns = draft.routing_patterns.split("\n").map((s) => s.trim()).filter(Boolean);
  const matches = patterns.length > 0 && patternMatches(patterns, tester);

  const save = useMutation({
    mutationFn: () =>
      editing
        ? models.update(editing.id, draftToRequest(draft))
        : models.create(draftToRequest(draft)),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["models"] }); onDone(); },
  });

  function submit(e: React.FormEvent) {
    e.preventDefault();
    setSubmitted(true);
    if (!validation.ok) return;   // client-side gate — never eat a raw 400
    save.mutate();
  }

  const showErr = (k: keyof typeof validation.errors) => submitted && validation.errors[k];

  return (
    <form className="space-y-5" onSubmit={submit}>
      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-provider">Provider</Label>
          <Select value={draft.provider_name} onValueChange={(v) => setDraft({ ...draft, provider_name: v })}>
            <SelectTrigger id="mf-provider"><SelectValue placeholder="Pick a provider" /></SelectTrigger>
            <SelectContent>
              {providerNames.map((n) => <SelectItem key={n} value={n}>{n}</SelectItem>)}
            </SelectContent>
          </Select>
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-id">Model ID</Label>
          <Input id="mf-id" className="font-data" value={draft.model_id} disabled={!!editing}
            onChange={(e) => setDraft({ ...draft, model_id: e.target.value })} placeholder="deepseek-chat" />
        </div>
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="mf-aliases">Aliases</Label>
        <Input id="mf-aliases" className="font-data" value={draft.aliases}
          onChange={(e) => setDraft({ ...draft, aliases: e.target.value })} placeholder="deepseek, ds-chat" />
      </div>

      {/* prices + live cost preview */}
      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-in">Input $/1k tokens</Label>
          <Input id="mf-in" type="number" step="0.0001" className="font-data" value={draft.input_per1k}
            onChange={(e) => setDraft({ ...draft, input_per1k: e.target.value })} placeholder="0.0002" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-out">Output $/1k tokens</Label>
          <Input id="mf-out" type="number" step="0.0001" className="font-data" value={draft.output_per1k}
            onChange={(e) => setDraft({ ...draft, output_per1k: e.target.value })} placeholder="0.0006" />
        </div>
      </div>
      {(draft.input_per1k || draft.output_per1k) && (
        <p className="text-xs text-ink-soft">
          ≈ <span className="font-data font-medium text-ink">${cost.toFixed(2)}/day</span> at 1k requests
          <span className="text-ink-faint"> (500 in / 500 out per call)</span>
        </p>
      )}

      <div className="grid grid-cols-2 gap-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-ctx">Context window</Label>
          <Input id="mf-ctx" type="number" className="font-data" value={draft.context_window}
            onChange={(e) => setDraft({ ...draft, context_window: e.target.value })} placeholder="128000" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="mf-maxout">Max output</Label>
          <Input id="mf-maxout" type="number" className="font-data" value={draft.max_output}
            onChange={(e) => setDraft({ ...draft, max_output: e.target.value })} placeholder="4096" />
        </div>
      </div>

      {/* routing patterns + live tester */}
      <div className="space-y-1.5">
        <Label htmlFor="mf-patterns">Routing patterns</Label>
        <textarea id="mf-patterns"
          className="h-20 w-full rounded-(--radius-control) border border-hairline bg-ground p-3 font-data text-sm text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
          value={draft.routing_patterns}
          onChange={(e) => setDraft({ ...draft, routing_patterns: e.target.value })}
          placeholder={"^deepseek-\n^ds-"} />
        <div className="flex items-center gap-2 pt-1">
          <span className="text-xs text-ink-faint">Does</span>
          <Input className="h-7 w-40 font-data text-xs" value={tester} aria-label="Pattern test input"
            onChange={(e) => setTester(e.target.value)} />
          <span className="text-xs text-ink-faint">match?</span>
          {patterns.length > 0 && (
            <span className={`text-xs font-medium ${matches ? "text-ok" : "text-ink-faint"}`}>
              {matches ? "✓ yes" : "no match"}
            </span>
          )}
        </div>
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="mf-fallback">Fallback model</Label>
        <Input id="mf-fallback" className="font-data" value={draft.fallback_model}
          onChange={(e) => setDraft({ ...draft, fallback_model: e.target.value })} placeholder="gpt-4o-mini" />
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="mf-tags">Tags</Label>
        <Input id="mf-tags" className="font-data" value={draft.tags}
          onChange={(e) => setDraft({ ...draft, tags: e.target.value })} placeholder="chat, reasoning" />
      </div>

      {/* lifecycle */}
      <div className="rounded-(--radius-control) border border-hairline bg-surface/50 p-4 space-y-4">
        <div className="space-y-1.5">
          <Label htmlFor="mf-lifecycle">Lifecycle</Label>
          <Select value={draft.lifecycle} onValueChange={(v) => setDraft({ ...draft, lifecycle: v as ModelDraft["lifecycle"] })}>
            <SelectTrigger id="mf-lifecycle"><SelectValue /></SelectTrigger>
            <SelectContent>
              <SelectItem value="ACTIVE">Active</SelectItem>
              <SelectItem value="DEPRECATED">Deprecated</SelectItem>
              <SelectItem value="RETIRED">Retired</SelectItem>
            </SelectContent>
          </Select>
          {showErr("lifecycle") && <p role="alert" className="text-xs text-danger">{validation.errors.lifecycle}</p>}
        </div>

        {draft.lifecycle === "DEPRECATED" && (
          <div className="space-y-1.5">
            <Label htmlFor="mf-retire">Retirement date</Label>
            <Input id="mf-retire" type="date" className="w-48 font-data" value={draft.retirement_date}
              onChange={(e) => setDraft({ ...draft, retirement_date: e.target.value })} />
            {showErr("retirement_date") && <p role="alert" className="text-xs text-danger">{validation.errors.retirement_date}</p>}
          </div>
        )}

        {draft.lifecycle === "RETIRED" && (
          <div className="space-y-2">
            <div className="space-y-1.5">
              <Label htmlFor="mf-successor">Successor model</Label>
              <Input id="mf-successor" className="font-data" value={draft.successor_model}
                disabled={draft.no_successor_ack}
                onChange={(e) => setDraft({ ...draft, successor_model: e.target.value })} placeholder="deepseek-v3" />
            </div>
            <label className="flex items-center gap-2 text-sm text-ink-soft">
              <input type="checkbox" checked={draft.no_successor_ack}
                onChange={(e) => setDraft({ ...draft, no_successor_ack: e.target.checked })} />
              This model has no successor
            </label>
            {showErr("successor_model") && <p role="alert" className="text-xs text-danger">{validation.errors.successor_model}</p>}
          </div>
        )}
      </div>

      <div className="flex items-center justify-between border-t border-hairline pt-4">
        <div className="flex items-center gap-2">
          <Switch id="mf-enabled" checked={draft.enabled}
            onCheckedChange={(on) => setDraft({ ...draft, enabled: on })} />
          <Label htmlFor="mf-enabled">Enabled</Label>
        </div>
        <div className="flex gap-2">
          <Button type="button" variant="outline" onClick={onDone} disabled={save.isPending}>Cancel</Button>
          <Button type="submit" disabled={save.isPending || !draft.provider_name || !draft.model_id.trim()}>
            {save.isPending ? "Saving…" : editing ? "Save changes" : "Add model"}
          </Button>
        </div>
      </div>

      {save.error instanceof ApiError && <p role="alert" className="text-sm text-danger">{save.error.message}</p>}
    </form>
  );
}

export { emptyModelDraft, fromModel };
