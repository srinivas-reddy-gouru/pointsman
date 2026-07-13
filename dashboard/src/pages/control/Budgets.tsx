import { useState } from "react";
import { Link } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { control } from "@/lib/control";
import { orgs, type BudgetWindow, type Organization, type OrgLimits } from "@/lib/orgs";
import { ConfigCard } from "@/components/control/ConfigEntry";
import { RegistryTable, Td, Th } from "@/components/registry/RegistryTable";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";

/**
 * Control › Budgets & limits — three layers, honestly separated (P5a):
 *  1. engine globals — gateway config, read-only with badges (refreshable, mostly);
 *  2. ORG limits — DB-truth, so THIS page's one real editor (five fields, the full truth;
 *     changes audit and bite immediately via the identity-cache fan-out);
 *  3. per-key limits — DB-truth too, already editable on the Keys page (linked, not duplicated).
 */
export default function ControlBudgets() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  const orgList = useQuery({ queryKey: ["orgs"], queryFn: orgs.list });
  const [editing, setEditing] = useState<Organization | null>(null);

  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;

  return (
    <div className="space-y-5">
      <header>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Budgets &amp; limits</h1>
        <p className="mt-1 max-w-2xl text-sm text-ink-soft">
          Three layers: engine-wide ceilings (gateway config), per-organization limits
          (editable here — they're database truth), and per-key limits
          (on <Link to="/connect/keys" className="font-medium text-primary-deep hover:underline">API keys</Link>).
          A request must clear all three.
        </p>
      </header>

      <ConfigCard title="Organization limits — the editable layer">
        {!orgList.data ? <div className="h-16" aria-busy="true" /> : (
          <RegistryTable head={
            <><Th>Organization</Th><Th className="text-right">RPM</Th><Th className="text-right">TPM</Th>
              <Th className="text-right">Budget</Th><Th className="text-right">Concurrency</Th>
              <Th>Window</Th><Th /></>
          }>
            {orgList.data.map((o) => (
              <tr key={o.id}>
                <Td><span className="text-[13px] font-medium text-ink">{o.name}</span></Td>
                <Td className="text-right font-data text-xs">{cap(o.rpm_limit)}</Td>
                <Td className="text-right font-data text-xs">{cap(o.tpm_limit)}</Td>
                <Td className="text-right font-data text-xs">{o.max_budget == null ? uncapped() : `$${o.max_budget}`}</Td>
                <Td className="text-right font-data text-xs">{cap(o.concurrency_limit)}</Td>
                <Td><span className="font-data text-xs text-ink-soft">{o.budget_window ?? "MONTHLY"}</span></Td>
                <Td className="text-right">
                  <Button variant="outline" size="sm" data-testid={`edit-limits-${o.name}`}
                    onClick={() => setEditing(o)}>Edit limits</Button>
                </Td>
              </tr>
            ))}
          </RegistryTable>
        )}
      </ConfigCard>

      <ConfigCard title="Engine globals — gateway config" entries={q.data.budgets} />

      {editing && <LimitsDialog org={editing} onClose={() => setEditing(null)} />}
    </div>
  );
}

function cap(v: number | null) {
  return v == null ? uncapped() : String(v);
}
function uncapped() {
  return <span className="text-ink-faint">uncapped</span>;
}

/** The five-field editor over the five-field truth — a partial editor edits blind. */
function LimitsDialog({ org, onClose }: { org: Organization; onClose: () => void }) {
  const qc = useQueryClient();
  const [rpm, setRpm] = useState(org.rpm_limit?.toString() ?? "");
  const [tpm, setTpm] = useState(org.tpm_limit?.toString() ?? "");
  const [budget, setBudget] = useState(org.max_budget?.toString() ?? "");
  const [concurrency, setConcurrency] = useState(org.concurrency_limit?.toString() ?? "");
  const [window, setWindow] = useState<BudgetWindow>(org.budget_window ?? "MONTHLY");

  const save = useMutation({
    mutationFn: () => {
      const limits: OrgLimits = {
        rpm_limit: rpm.trim() ? Number(rpm) : null,
        tpm_limit: tpm.trim() ? Number(tpm) : null,
        max_budget: budget.trim() ? Number(budget) : null,
        concurrency_limit: concurrency.trim() ? Number(concurrency) : null,
        budget_window: window,
      };
      return orgs.updateLimits(org.id, limits);
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["orgs"] });
      onClose();
    },
  });

  const num = (label: string, id: string, value: string, set: (s: string) => void) => (
    <div className="space-y-1.5">
      <Label htmlFor={id}>{label}</Label>
      <Input id={id} inputMode="numeric" value={value} onChange={(e) => set(e.target.value)}
        placeholder="uncapped" />
    </div>
  );

  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>Limits — {org.name}</DialogTitle>
        </DialogHeader>
        <p className="text-[12.5px] text-ink-soft">
          Blank means uncapped. Changes audit and take effect immediately — cached identities
          are invalidated on save.
        </p>
        <div className="grid grid-cols-2 gap-3">
          {num("RPM limit", "ol-rpm", rpm, setRpm)}
          {num("TPM limit", "ol-tpm", tpm, setTpm)}
          {num("Budget (USD)", "ol-budget", budget, setBudget)}
          {num("Concurrency", "ol-conc", concurrency, setConcurrency)}
          <div className="col-span-2 space-y-1.5">
            <Label htmlFor="ol-window">Budget window</Label>
            <Select value={window} onValueChange={(v) => setWindow(v as BudgetWindow)}>
              <SelectTrigger id="ol-window"><SelectValue /></SelectTrigger>
              <SelectContent>
                <SelectItem value="DAILY">Daily (resets 00:00 UTC)</SelectItem>
                <SelectItem value="WEEKLY">Weekly (resets Monday)</SelectItem>
                <SelectItem value="MONTHLY">Monthly (resets the 1st)</SelectItem>
              </SelectContent>
            </Select>
          </div>
        </div>
        {save.isError && (
          <p className="text-[12.5px] font-medium text-[#c4373d]">
            {(save.error as Error).message}
          </p>
        )}
        <div className="flex justify-end gap-2 pt-1">
          <Button variant="outline" onClick={onClose}>Cancel</Button>
          <Button data-testid="save-limits" onClick={() => save.mutate()} disabled={save.isPending}>
            {save.isPending ? "Saving…" : "Save limits"}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}
