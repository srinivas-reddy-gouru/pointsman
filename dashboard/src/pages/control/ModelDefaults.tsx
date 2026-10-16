import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useParams } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Lock } from "lucide-react";
import { orgs, type OrgDefaultModel } from "@/lib/orgs";
import { models as modelsClient } from "@/lib/registry";
import { ApiError } from "@/lib/api";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import { useAuth } from "@/auth/AuthContext";

/**
 * Model defaults (16 Oct 2026; layout authority: design-prototypes/bandit-routing-controls-prototype.html, tab 2). The
 * tenant's default model for a request that names none, and who it reaches. Retention-shaped: one control, then
 * disclosures.
 *
 *  - The reach is the server's (one indexed count over the org's active keys); the page never counts keys itself.
 *  - The write is free text on purpose (a routing group is a valid default) and the server adjudicates. When the name
 *    is not a registered model, alias or group the page says what then happens, rather than refusing.
 *  - The gateway-wide setting is shown, locked: a TENANT_ADMIN cannot change it, so there is no control for it.
 *
 * A TENANT_ADMIN reaches it at /control/model-defaults for their own org; an ADMIN from the org roster
 * (/admin-area/orgs/:orgId/model-defaults).
 */
export default function ModelDefaults() {
  const { me } = useAuth();
  const params = useParams();
  const orgId = params.orgId ?? me?.orgId;
  if (!orgId) {
    return <div className="mx-auto max-w-[660px] pt-10 text-[13px] text-ink-soft">
      Model defaults is an organization-scoped page. Open it from an organization.</div>;
  }
  const canEdit = me?.role === "ADMIN" || me?.role === "TENANT_ADMIN";
  return <DefaultsPage orgId={orgId} canEdit={canEdit} />;
}

function DefaultsPage({ orgId, canEdit }: { orgId: string; canEdit: boolean }) {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ["org-default-model", orgId], queryFn: () => orgs.defaultModel(orgId) });
  const modelQ = useQuery({ queryKey: ["models"], queryFn: modelsClient.list });
  const [input, setInput] = useState<string | null>(null);   // null = not yet touched
  const [serverError, setServerError] = useState<string | null>(null);
  const save = useMutation({
    mutationFn: (model: string | null) => orgs.updateDefaultModel(orgId, model),
    onSuccess: () => {
      setServerError(null);
      setInput(null);
      void qc.invalidateQueries({ queryKey: ["org-default-model", orgId] });
      void qc.invalidateQueries({ queryKey: ["key-resolution"] });
    },
    onError: (e) => setServerError(e instanceof ApiError ? e.message : String(e)),
  });

  if (q.isError) return <QueryProblem title="Could not load model defaults" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading model defaults..." />;
  const d: OrgDefaultModel = q.data;
  const shown = input ?? d.default_model ?? "";
  const options = (modelQ.data ?? []).filter((m) => m.enabled).map((m) => m.model_id);
  const refuseAll = d.gateway_omitted_model === "refuse";

  return (
    <div className="mx-auto max-w-[660px] pb-16">
      <PageTitle page="model-defaults" className="text-[20px] font-medium tracking-tight text-ink">Model defaults</PageTitle>
      <p className="mt-1 text-[13px] text-ink-soft">Scope: this organization. What a request that names no model gets.</p>

      <section className="mt-5 rounded-[12px] border border-hairline px-4.5 py-4">
        <div className="text-[13.5px] font-medium text-ink">Tenant default model</div>
        <p className="mt-0.5 text-[12.5px] leading-relaxed text-ink-soft">
          Used for a request with no model when the key has no default of its own. Each key resolves it inside its own
          allowed set.
        </p>
        <div className="mt-3 flex flex-wrap items-center gap-2.5">
          <Input value={shown} list="model-default-options" aria-label="Tenant default model" disabled={!canEdit}
            placeholder="No tenant default" onChange={(e) => setInput(e.target.value)}
            className={cn("h-8 w-64 font-data text-[13px]", serverError && "border-[#e9b4b4] bg-[#fffafa]")} />
          <datalist id="model-default-options">{options.map((m) => <option key={m} value={m} />)}</datalist>
          {canEdit && (
            <>
              <button type="button" data-testid="default-save" disabled={save.isPending}
                onClick={() => save.mutate(shown.trim() === "" ? null : shown.trim())}
                className="rounded-(--radius-control) bg-primary px-4 py-1.5 text-[12.5px] font-medium text-white">
                Save
              </button>
              {d.default_model && (
                <button type="button" data-testid="default-clear" disabled={save.isPending}
                  onClick={() => save.mutate(null)}
                  className="rounded-(--radius-control) border border-hairline px-3 py-1.5 text-[12.5px] text-ink-soft">
                  Clear
                </button>
              )}
            </>
          )}
          <span className="text-[11.5px] text-ink-faint" data-testid="default-hint">
            {d.default_model ? `currently ${d.default_model}` : "no tenant default set"}
          </span>
        </div>
        {d.default_model && d.known === false && (
          <div data-testid="default-unknown"
            className="mt-2.5 rounded-(--radius-control) bg-[#fbf0dc] px-3 py-2 text-[12.5px] leading-relaxed text-[#8a5300]">
            {d.default_model} is not a registered model, alias or routing group. A key with no default of its own
            continues down the path: the semantic group match, then the cheapest model it may use.
          </div>
        )}
        {serverError && (
          <div data-testid="default-error"
            className="mt-2.5 rounded-(--radius-control) bg-[#fcebeb] px-3 py-2 text-[12.5px] leading-relaxed text-[#791f1f]">
            <b className="font-medium">Not saved.</b> {serverError} The tenant default is still{" "}
            {d.default_model ?? "unset"}.
          </div>
        )}
      </section>

      <SectionTitle>Who uses it</SectionTitle>
      <div data-testid="default-reach" className="overflow-hidden rounded-[12px] border border-hairline">
        <Row name="Keys with no default of their own" sub="These use the tenant default."
          value={d.keys_inheriting.toLocaleString()} />
        <Row name="Keys with their own default" sub="Their default wins over the tenant's."
          value={d.keys_own_default.toLocaleString()} />
        <Row name="Keys that refuse a request with no model"
          sub={refuseAll ? "Set on the key. The gateway refuses by default too, so every key without its own setting refuses."
            : "Set on the key. The default is never used on these."}
          value={d.keys_refusing.toLocaleString()} />
      </div>
      <p className="mt-2 text-[11.5px] text-ink-faint">Counts are over the organization's {d.keys_active.toLocaleString()} active keys.</p>

      <SectionTitle>Set by the operator</SectionTitle>
      <div className="overflow-hidden rounded-[12px] border border-hairline">
        <Row locked name="Request with no model, gateway-wide"
          sub="Route (fail safe) or refuse with 400 model_required (fail fast). A key may override it."
          value={d.gateway_omitted_model} />
      </div>
    </div>
  );
}

function SectionTitle({ children }: { children: React.ReactNode }) {
  return <div className="mt-6 mb-1.5 px-0.5 text-[11px] uppercase tracking-[0.04em] text-ink-faint">{children}</div>;
}

function Row({ name, sub, value, locked }: { name: string; sub: string; value: string; locked?: boolean }) {
  return (
    <div className="grid grid-cols-[1fr_100px] items-center gap-2.5 border-t border-hairline px-3.5 py-2.5 first:border-t-0">
      <div>
        <div className={cn("text-[13px]", locked ? "text-ink-soft" : "text-ink")}>
          {name}
          {locked && (
            <span className="ml-1.5 inline-flex items-center gap-1 rounded-[5px] bg-[#f2f0fb] px-1.5 py-px align-[1px] text-[9.5px] text-[#4a3a9c]">
              <Lock aria-hidden className="size-2.5" /> operator
            </span>
          )}
        </div>
        <div className="mt-px text-[11.5px] leading-snug text-ink-faint">{sub}</div>
      </div>
      <div className="text-right font-data text-[13px] text-ink">{value}</div>
    </div>
  );
}
