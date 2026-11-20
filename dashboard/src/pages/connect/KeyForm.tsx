import { useCollection } from "@/lib/useCollection";
import { catalogLookup } from "@/lib/catalog";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useCatalogPage } from "@/lib/useCatalogPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useState } from "react";
import { useMutation } from "@tanstack/react-query";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Badge } from "@/components/ui/badge";
import { keys, type IssuedKey, type IssueKeyRequest } from "@/lib/keys";

/**
 * The create-key form (drawer body). Every field optional EXCEPT kind (V34): a key must say
 * whose it is, and there is deliberately no preselected answer - defaulting to service would
 * mean nobody ever declares personal, defaulting to personal would kill team integrations when
 * their creator leaves. Each other field's why-copy says what leaving it blank means.
 * On 201, hands the IssuedKey (raw key, once) straight UP to the reveal - never stored here.
 */
export function KeyForm({
  orgId,
  appId,
  userId,
  onIssued,
  onCancel,
}: {
  orgId: string;
  /** Slice 1a — when set, the key is issued STANDALONE under this app; else under the org. */
  appId?: string;
  /** Slice 1b — when set, the key is ATTRIBUTED to this user (takes precedence over app/org). */
  userId?: string;
  modelOptions: string[];
  onIssued: (issued: IssuedKey) => void;
  onCancel: () => void;
}) {
  const [label, setLabel] = useState("");
  const [kind, setKind] = useState<"personal" | "service" | "">("");
  const [allowed, setAllowed] = useState<string[]>([]);
  const scope = { orgId, appId, userId };
  const catalog = useCatalogPage(undefined,true,"all",scope);
  const selected = useCollection(allowed,m => m);
  const modelChoices = { ...catalog, visible: catalog.visible.map(m => m.id) };
  const [budget, setBudget] = useState("");
  const [rpm, setRpm] = useState("");
  const [tpm, setTpm] = useState("");
  const [expires, setExpires] = useState("");

  const create = useMutation({
    mutationFn: async () => {
      const found = new Set((await catalogLookup(allowed,scope)).map(m => m.id));
      if (allowed.some(id => !found.has(id))) throw new Error("A selected model is unavailable in this configuration scope. Review all selected IDs before creating the key.");
      const body: IssueKeyRequest = {
        kind: kind as "personal" | "service",   // submit is gated until chosen
        label: label.trim() || null,
        allowed_models: allowed,
        budget_usd: budget.trim() ? Number(budget) : null,
        rate_limit_rpm: rpm.trim() ? Number(rpm) : null,
        rate_limit_tpm: tpm.trim() ? Number(tpm) : null,
        expires_at: expires ? new Date(`${expires}T00:00:00Z`).toISOString() : null,
      };
      return userId ? keys.createForUser(userId, body)
           : appId ? keys.createInApp(appId, body)
           : keys.create(orgId, body);
    },
    onSuccess: onIssued,
  });

  const toggle = (m: string) =>
    setAllowed((a) => (a.includes(m) ? a.filter((x) => x !== m) : [...a, m]));

  const numbersOk =
    (!budget.trim() || Number(budget) > 0) &&
    (!rpm.trim() || Number(rpm) > 0) &&
    (!tpm.trim() || Number(tpm) > 0);

  return (
    <form className="space-y-5" onSubmit={(e) => { e.preventDefault(); create.mutate(); }}>
      <div className="space-y-1.5">
        <Label htmlFor="kf-label">Label</Label>
        <Input id="kf-label" value={label} onChange={(e) => setLabel(e.target.value)} placeholder="prod-checkout-bot" />
        <p className="text-xs text-ink-faint">A name you'll recognize in the list - the key itself is unreadable by design.</p>
      </div>

      <div className="space-y-1.5">
        <Label>Kind</Label>
        <div className="grid grid-cols-2 gap-2">
          <button type="button" onClick={() => setKind("personal")} aria-pressed={kind === "personal"}
            className={"rounded-control border p-2.5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary "
              + (kind === "personal" ? "border-primary bg-primary/5" : "border-hairline")}>
            <div className="text-[12.5px] font-medium">Personal</div>
            <p className="text-xs text-ink-faint">Tied to your account. For your own use.</p>
          </button>
          <button type="button" onClick={() => setKind("service")} aria-pressed={kind === "service"}
            className={"rounded-control border p-2.5 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary "
              + (kind === "service" ? "border-primary bg-primary/5" : "border-hairline")}>
            <div className="text-[12.5px] font-medium">Service</div>
            <p className="text-xs text-ink-faint">Belongs to this scope. Outlives its creator.</p>
          </button>
        </div>
        <p className="text-xs text-ink-faint">
          {kind === "" ? "Required - a key says whose it is before it can exist." : "\u00A0"}
        </p>
      </div>

      <div className="space-y-1.5">
        <Label>Allowed models</Label>
        <CollectionBrowser collection={modelChoices} label="allowed models" />
        <p className="text-xs text-ink-soft">{allowed.length} selected across all pages. Choices are for this configuration placement; they are not an access grant.</p>
        {catalog.query.isError && <QueryProblem title="Could not load model choices" onRetry={() => void catalog.query.refetch()} />}
        {allowed.length > 0 && <div className="space-y-2"><CollectionBrowser collection={selected} label="selected allowed models" />{selected.visible.map(id => <button type="button" className="mr-2 text-xs text-primary-deep" key={id} onClick={() => toggle(id)}>Remove {id}</button>)}</div>}
        <div className="flex flex-wrap gap-1.5">
          {modelChoices.visible.map((m) => {
            const on = allowed.includes(m);
            return (
              <button key={m} type="button" onClick={() => toggle(m)} aria-pressed={on}
                className="rounded-full focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary">
                <Badge variant={on ? "primary" : "neutral"} className="cursor-pointer">
                  <span className="font-data">{m}</span>
                </Badge>
              </button>
            );
          })}
          {catalog.countKnown && catalog.count === 0 && (
            <p className="text-xs text-ink-faint">No enabled models yet - add one under Connect -&gt; Models.</p>
          )}
        </div>
        <p className="text-xs text-ink-faint">
          {allowed.length === 0
            ? "None selected = the key can use every model. Pick some to scope it down."
            : `Scoped to ${allowed.length} model${allowed.length > 1 ? "s" : ""} - anything else gets a real 403.`}
        </p>
      </div>

      <div className="grid grid-cols-3 gap-3">
        <div className="space-y-1.5">
          <Label htmlFor="kf-budget">Budget (USD)</Label>
          <Input id="kf-budget" className="font-data" inputMode="decimal" value={budget}
            onChange={(e) => setBudget(e.target.value)} placeholder="unlimited" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="kf-rpm">RPM</Label>
          <Input id="kf-rpm" className="font-data" inputMode="numeric" value={rpm}
            onChange={(e) => setRpm(e.target.value)} placeholder="unlimited" />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="kf-tpm">TPM</Label>
          <Input id="kf-tpm" className="font-data" inputMode="numeric" value={tpm}
            onChange={(e) => setTpm(e.target.value)} placeholder="unlimited" />
        </div>
      </div>
      <p className="-mt-3 text-xs text-ink-faint">
        Budget in USD, enforced over the engine window; requests and tokens per minute. Blank = unlimited.
      </p>

      <div className="space-y-1.5">
        <Label htmlFor="kf-expires">Expires</Label>
        <Input id="kf-expires" type="date" className="font-data" value={expires}
          onChange={(e) => setExpires(e.target.value)} />
        <p className="text-xs text-ink-faint">Blank = the key lives until you revoke it.</p>
      </div>

      <div className="flex justify-end gap-2 pt-1">
        <Button type="button" variant="outline" onClick={onCancel} disabled={create.isPending}>Cancel</Button>
        <Button type="submit" disabled={create.isPending || !numbersOk || kind === ""}>
          {create.isPending ? "Creating..." : "Create key"}
        </Button>
      </div>
      {create.error instanceof Error && <p role="alert" className="text-sm text-danger">{create.error.message}</p>}
    </form>
  );
}
