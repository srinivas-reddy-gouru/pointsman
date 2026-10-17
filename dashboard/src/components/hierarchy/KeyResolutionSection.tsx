import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { keys, type KeyResolution, type ResolutionField } from "@/lib/keys";
import { ApiError } from "@/lib/api";
import { Button } from "@/components/ui/button";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { cn } from "@/lib/utils";

/**
 * A key's model resolution (layout authority: design-prototypes/bandit-routing-controls-prototype.html, tab 1). What a
 * request on this key gets when it names no model, an unknown model or a model outside its allowed set.
 *
 *  - EFFECTIVE FROM THE SERVER, never recomputed: each row shows the value requests get and its source (this key, the
 *    tenant, the gateway). A key with nothing stored is not "unset"; it follows the next level, and the chip says which.
 *  - THE WRITE REPLACES EVERY FIELD (PUT /admin/keys/{id}/policy, null clears), so Save sends back every field this
 *    read returned, including the two this form does not edit (fallback mode, route preference) and the successor
 *    flag. Nothing the page did not show is cleared.
 *  - The server adjudicates: a refused save shows the server's message and the stored values stay as they were.
 */
const SOURCE: Record<ResolutionField["source"], { label: string; cls: string }> = {
  key: { label: "set on this key", cls: "bg-primary-wash text-primary-deep" },
  tenant: { label: "from tenant", cls: "bg-[#e6f4ef] text-ok" },
  gateway: { label: "gateway setting", cls: "border border-hairline bg-surface text-ink-soft" },
  none: { label: "not set", cls: "border border-hairline bg-surface text-ink-soft" },
};

const OMITTED_HELP: Record<string, string> = {
  "": "Follows the gateway setting, and changes if the operator changes it.",
  route: "Route: the default model (this key's, then the tenant's), then the semantic group match, then the cheapest "
    + "model this key may use. Always answered; the gateway names its choice in X-Model-Resolution.",
  refuse: "Refuse: 400 model_required, nothing sent or billed. Suits clients with a strict contract; a client bug "
    + "that drops the model field surfaces at once.",
};

export function KeyResolutionSection({ keyId, modelOptions, canEdit }: {
  keyId: string;
  /** the models this key may use (its allow-list, else every enabled model) */
  modelOptions: string[];
  /** cosmetic: ADMIN, or a TENANT_ADMIN of the key's org - the server decides */
  canEdit: boolean;
}) {
  const q = useQuery({ queryKey: ["key-resolution", keyId], queryFn: () => keys.resolution(keyId) });
  const [editing, setEditing] = useState(false);

  if (q.isError) return <QueryProblem title="Could not load model resolution" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <p className="text-[12.5px] text-ink-faint">Loading model resolution...</p>;
  const r = q.data;

  return (
    <section data-testid="key-resolution">
      <div className="mb-2 text-[11px] font-semibold uppercase tracking-[0.08em] text-ink-faint">Model resolution</div>
      {editing
        ? <ResolutionEditor r={r} keyId={keyId} modelOptions={modelOptions} onDone={() => setEditing(false)} />
        : (
          <>
            <div className="overflow-hidden rounded-[12px] border border-hairline">
              <Row name="Default model" sub="Used when a request names no model."
                field={r.default_model} value={r.default_model.effective ?? "none"} />
              <Row name="Request with no model" sub="Route it (fail safe) or refuse it with 400 model_required (fail fast)."
                field={r.omitted_model} value={r.omitted_model.effective ?? ""} />
              <Row name="Unknown model name" sub="A name the gateway cannot resolve."
                field={r.unknown_model} value={r.unknown_model.effective ?? ""} />
              <Row name="Model outside the allowed set" sub="A real model this key may not use."
                field={r.on_denied} value={r.on_denied.effective ?? ""} />
            </div>
            <p data-testid="resolution-effect"
              className="mt-2.5 rounded-(--radius-control) bg-surface px-3 py-2 text-[12.5px] leading-relaxed text-ink-soft">
              {effectSentence(r)}
            </p>
            <div className="mt-2.5 flex justify-end">
              {canEdit
                ? <Button variant="outline" size="sm" data-testid="edit-resolution" onClick={() => setEditing(true)}>
                    Edit resolution</Button>
                : <span className="text-[11.5px] text-ink-faint">Only an admin of this organization can change these.</span>}
            </div>
          </>
        )}
    </section>
  );
}

/** What this key does today with a request that names no model, in one sentence. */
function effectSentence(r: KeyResolution): string {
  const dm = r.default_model.effective;
  if (r.omitted_model.effective === "refuse") {
    return "A request with no model gets 400 model_required; nothing is sent or billed."
      + (dm ? ` The default ${dm} is not used while this key refuses.` : "");
  }
  if (dm) {
    return `A request with no model is sent to ${dm} (${r.default_model.source === "key" ? "this key's default" : "the tenant default"}), `
      + "inside this key's allowed set.";
  }
  return "A request with no model continues down the path: the semantic group match, then the cheapest model this key "
    + "may use. The gateway names its choice in X-Model-Resolution.";
}

function Row({ name, sub, field, value }: { name: string; sub: string; field: ResolutionField; value: string }) {
  const s = SOURCE[field.source];
  return (
    <div className="grid grid-cols-[1fr_auto] items-center gap-3 border-t border-hairline px-3.5 py-2.5 first:border-t-0">
      <div>
        <div className="text-[13px] text-ink">{name}</div>
        <div className="mt-px text-[11.5px] leading-snug text-ink-faint">{sub}</div>
      </div>
      <div className="text-right">
        <span className="font-data text-[13px] text-ink">{value}</span>
        <span data-testid={`source-${name}`} className={cn("ml-1.5 inline-block rounded-[5px] px-1.5 py-px align-[1px] text-[10.5px]", s.cls)}>
          {s.label}
        </span>
      </div>
    </div>
  );
}

function ResolutionEditor({ r, keyId, modelOptions, onDone }: {
  r: KeyResolution; keyId: string; modelOptions: string[]; onDone: () => void;
}) {
  const qc = useQueryClient();
  const [dm, setDm] = useState(r.default_model.stored ?? "");
  const [om, setOm] = useState(r.omitted_model.stored ?? "");
  const [um, setUm] = useState(r.unknown_model.stored ?? "");
  const [od, setOd] = useState(r.on_denied.stored ?? "");
  const [error, setError] = useState<string | null>(null);
  // a stored default outside today's options is kept selectable, never silently dropped
  const options = dm && !modelOptions.includes(dm) ? [dm, ...modelOptions] : modelOptions;

  const save = useMutation({
    // THE FULL REPLACE: every field the read returned goes back, the unedited ones as they were.
    mutationFn: () => keys.updatePolicy(keyId, {
      default_model: dm || null,
      omitted_model: (om || null) as "route" | "refuse" | null,
      unknown_model: um || null,
      on_denied: od || null,
      fallback_mode: r.fallback_mode,
      route_preference: r.route_preference,
      successor_inherits_allowlist: r.successor_inherits_allowlist,
    }),
    onSuccess: () => {
      setError(null);
      void qc.invalidateQueries({ queryKey: ["key-resolution", keyId] });
      onDone();
    },
    onError: (e) => setError(e instanceof ApiError ? e.message : String(e)),
  });

  return (
    <div data-testid="resolution-editor" className="rounded-[12px] border border-hairline px-3.5 py-3">
      <Field label="Default model" htmlFor="res-dm">
        <select id="res-dm" value={dm} onChange={(e) => setDm(e.target.value)}
          className="h-8 w-full rounded-(--radius-control) border border-hairline bg-ground px-2 text-[13px]">
          <option value="">{r.default_model.inherited ? `Use the tenant default (${r.default_model.inherited})` : "No default"}</option>
          {options.map((m) => <option key={m} value={m}>{m}</option>)}
        </select>
        <p className="mt-1 text-[11.5px] text-ink-faint">Models this key may use. The key's own default wins over the tenant's.</p>
      </Field>
      <Field label="Request with no model">
        <div role="radiogroup" aria-label="Request with no model" className="inline-flex overflow-hidden rounded-(--radius-control) border border-hairline">
          {[["", `Gateway setting (${r.omitted_model.inherited})`], ["route", "Route"], ["refuse", "Refuse"]].map(([v, label]) => (
            <label key={v} className={cn("cursor-pointer border-l border-hairline px-3 py-1.5 text-[12.5px] first:border-l-0",
              om === v ? "bg-primary-wash font-medium text-primary-deep" : "text-ink-soft")}>
              <input type="radio" name={`om-${keyId}`} value={v} checked={om === v} onChange={() => setOm(v)} className="sr-only" />
              {label}
            </label>
          ))}
        </div>
        <p data-testid="omitted-help" className="mt-1 text-[11.5px] leading-relaxed text-ink-faint">{OMITTED_HELP[om]}</p>
      </Field>
      <Field label="Unknown model name" htmlFor="res-um">
        <select id="res-um" value={um} onChange={(e) => setUm(e.target.value)}
          className="h-8 w-full rounded-(--radius-control) border border-hairline bg-ground px-2 text-[13px]">
          <option value="">{`Gateway setting (${r.unknown_model.inherited})`}</option>
          <option value="reject">reject</option>
          <option value="resolve-only">resolve-only</option>
          <option value="fallback-to-allowed">fallback-to-allowed</option>
        </select>
      </Field>
      <Field label="Model outside the allowed set" htmlFor="res-od">
        <select id="res-od" value={od} onChange={(e) => setOd(e.target.value)}
          className="h-8 w-full rounded-(--radius-control) border border-hairline bg-ground px-2 text-[13px]">
          <option value="">{`Gateway setting (${r.on_denied.inherited})`}</option>
          <option value="reject">reject</option>
          <option value="substitute">substitute</option>
        </select>
      </Field>
      <p className="mt-1 text-[11.5px] text-ink-faint">
        Saving writes these four together and keeps this key's fallback mode and route preference as they are. A field
        left on the gateway or tenant setting stores nothing on the key.
      </p>
      {error && (
        <div data-testid="resolution-error"
          className="mt-2.5 rounded-(--radius-control) bg-[#fcebeb] px-3 py-2 text-[12.5px] leading-relaxed text-[#791f1f]">
          <b className="font-medium">Not saved.</b> {error} The key's resolution is unchanged.
        </div>
      )}
      <div className="mt-3 flex justify-end gap-2">
        <Button variant="outline" size="sm" onClick={onDone}>Cancel</Button>
        <Button size="sm" data-testid="save-resolution" disabled={save.isPending} onClick={() => save.mutate()}>Save</Button>
      </div>
    </div>
  );
}

function Field({ label, htmlFor, children }: { label: string; htmlFor?: string; children: React.ReactNode }) {
  return (
    <div className="grid grid-cols-1 gap-1.5 py-2 sm:grid-cols-[180px_1fr] sm:gap-3">
      <label htmlFor={htmlFor} className="pt-1.5 text-[13px] text-ink">{label}</label>
      <div>{children}</div>
    </div>
  );
}
