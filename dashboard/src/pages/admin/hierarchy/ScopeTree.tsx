/**
 * Arc A - the scope tree, authorable. One page, three panels: the tree (any depth),
 * grants at the selected scope, and the effective-limits preview that names which
 * level binds. The existing org/app/user/key pages stay as the compatibility
 * surface; this page speaks the tree's own vocabulary.
 *
 * Refusals surface verbatim: a 403 on a grant is the delegation rule speaking
 * (grant only at or below your own strongest role, on your own path), and a 400
 * on create names the slug collision, the tenant wall, or the depth policy. The
 * page never rewords a server refusal - a reworded refusal is a second source of
 * truth that drifts.
 */
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ApiError } from "@/lib/api";
import {
  scopes, type GrantRole, type ScopeNode, type LimitsPreview, type PolicyPreview,
} from "@/lib/scopes";

const ROLES: GrantRole[] = ["OWNER", "ADMIN", "DEVELOPER", "VIEWER"];

function KindBadge({ kind }: { kind: string }) {
  const tone = kind === "PLATFORM" ? "bg-ink text-paper"
    : kind === "TENANT" ? "bg-accent-soft text-accent-strong"
    : "bg-surface-sunken text-ink-soft";
  return <span className={`rounded px-1.5 py-0.5 text-[11px] font-medium ${tone}`}>{kind}</span>;
}

function TreeRow({ node, depth, selected, onSelect }: {
  node: ScopeNode; depth: number; selected: string | null; onSelect: (n: ScopeNode) => void;
}) {
  const isSelected = selected === node.id;
  return (
    <>
      <button
        type="button"
        onClick={() => onSelect(node)}
        className={`flex w-full items-center gap-2 rounded px-2 py-1 text-left text-[13.5px] ${
          isSelected ? "bg-accent-soft/60 text-ink" : "text-ink-soft hover:bg-surface-sunken"
        }`}
        style={{ paddingLeft: `${8 + depth * 18}px` }}
      >
        <KindBadge kind={node.kind} />
        <span className="font-medium text-ink">{node.name}</span>
        <span className="text-[12px] text-ink-faint">/{node.slug}</span>
      </button>
      {(node.children ?? []).map((c) => (
        <TreeRow key={c.id} node={c} depth={depth + 1} selected={selected} onSelect={onSelect} />
      ))}
    </>
  );
}

function errText(e: unknown): string {
  return e instanceof ApiError ? e.message : "request failed";
}

export default function ScopeTree() {
  const qc = useQueryClient();
  const [selected, setSelected] = useState<ScopeNode | null>(null);
  const [name, setName] = useState("");
  const [slug, setSlug] = useState("");
  const [principalId, setPrincipalId] = useState("");
  const [role, setRole] = useState<GrantRole>("VIEWER");
  const [notice, setNotice] = useState<string | null>(null);

  const rootQ = useQuery({ queryKey: ["scope-root"], queryFn: scopes.root });
  const treeQ = useQuery({
    queryKey: ["scope-tree", rootQ.data?.id],
    queryFn: () => scopes.tree(rootQ.data!.id),
    enabled: !!rootQ.data,
  });
  const grantsQ = useQuery({
    queryKey: ["scope-grants", selected?.id],
    queryFn: () => scopes.grants(selected!.id),
    enabled: !!selected,
  });
  const previewQ = useQuery({
    queryKey: ["scope-preview", selected?.id],
    queryFn: () => scopes.preview(selected!.id),
    enabled: !!selected,
  });
  const policyQ = useQuery({
    queryKey: ["scope-policy", selected?.id],
    queryFn: () => scopes.policy(selected!.id),
    enabled: !!selected,
  });
  const policyPreviewQ = useQuery({
    queryKey: ["scope-policy-preview", selected?.id],
    queryFn: () => scopes.policyPreview(selected!.id),
    enabled: !!selected,
  });

  const createM = useMutation({
    mutationFn: () => scopes.create(selected!.id, name.trim(), slug.trim()),
    onSuccess: (created) => {
      setName(""); setSlug("");
      setNotice(created.warnings?.length ? created.warnings[0] : null);
      qc.invalidateQueries({ queryKey: ["scope-tree"] });
    },
  });
  const grantM = useMutation({
    mutationFn: () => scopes.grant(selected!.id, principalId.trim(), role),
    onSuccess: () => {
      setPrincipalId("");
      qc.invalidateQueries({ queryKey: ["scope-grants", selected?.id] });
    },
  });
  const revokeM = useMutation({
    mutationFn: (grantId: string) => scopes.revoke(grantId),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["scope-grants", selected?.id] }),
  });
  const [models, setModels] = useState("");
  const policyM = useMutation({
    mutationFn: () => scopes.policyCreate(selected!.id,
      models.split(",").map((m) => m.trim()).filter(Boolean)),
    onSuccess: () => {
      setModels("");
      qc.invalidateQueries({ queryKey: ["scope-policy", selected?.id] });
      qc.invalidateQueries({ queryKey: ["scope-policy-preview", selected?.id] });
    },
  });
  const policyDeleteM = useMutation({
    mutationFn: (policyId: string) => scopes.policyDelete(selected!.id, policyId),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["scope-policy", selected?.id] });
      qc.invalidateQueries({ queryKey: ["scope-policy-preview", selected?.id] });
    },
  });

  const preview: LimitsPreview | undefined = previewQ.data;
  const policyPreview: PolicyPreview | undefined = policyPreviewQ.data;

  return (
    <div className="mx-auto max-w-[1180px]">
      <div className="mb-5">
        <h1 className="text-[23px] font-semibold tracking-tight text-ink">Scope tree</h1>
        <p className="mt-1 text-[13.5px] text-ink-soft">
          Every scope at any depth, the grants that govern it, and which level a limit
          actually binds at. Adding a level here is a row, not a release.
        </p>
      </div>

      <div className="grid grid-cols-[minmax(300px,1fr)_minmax(380px,1.2fr)] gap-6">
        {/* the tree + create */}
        <div>
          <div className="rounded-lg border border-line bg-surface p-2">
            {treeQ.data
              ? <TreeRow node={treeQ.data} depth={0} selected={selected?.id ?? null} onSelect={setSelected} />
              : <p className="p-2 text-[13px] text-ink-faint">
                  {rootQ.isError ? errText(rootQ.error) : "Loading the tree..."}
                </p>}
          </div>

          {selected && (
            <div className="mt-4 rounded-lg border border-line bg-surface p-3">
              <p className="text-[13px] font-medium text-ink">
                New scope under {selected.name}
              </p>
              <p className="mt-0.5 text-[12px] text-ink-faint">
                Kind follows position: under the root it is a tenant, otherwise a group.
              </p>
              <div className="mt-2 flex gap-2">
                <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Name"
                       className="w-full rounded border border-line bg-paper px-2 py-1 text-[13px]" />
                <input value={slug} onChange={(e) => setSlug(e.target.value)} placeholder="slug"
                       className="w-40 rounded border border-line bg-paper px-2 py-1 text-[13px]" />
                <button type="button"
                        onClick={() => createM.mutate()}
                        disabled={!name.trim() || !slug.trim() || createM.isPending}
                        className="rounded bg-ink px-3 py-1 text-[13px] font-medium text-paper disabled:opacity-40">
                  Create
                </button>
              </div>
              {createM.isError && (
                <p className="mt-2 text-[12.5px] text-danger">{errText(createM.error)}</p>
              )}
              {notice && (
                <p className="mt-2 text-[12.5px] text-warn">{notice}</p>
              )}
            </div>
          )}
        </div>

        {/* grants + preview for the selected scope */}
        <div>
          {!selected && (
            <p className="text-[13.5px] text-ink-faint">Select a scope to see its grants and effective limits.</p>
          )}
          {selected && (
            <>
              <div className="rounded-lg border border-line bg-surface p-3">
                <p className="text-[13px] font-medium text-ink">Grants at {selected.name}</p>
                <div className="mt-2 space-y-1">
                  {(grantsQ.data ?? []).map((g) => (
                    <div key={g.id} className="flex items-center justify-between rounded bg-surface-sunken px-2 py-1">
                      <span className="text-[12.5px] text-ink">
                        <span className="font-medium">{g.role}</span>
                        <span className="text-ink-faint"> to </span>
                        <span className="font-mono text-[11.5px]">{g.principal_id}</span>
                        {g.expires_at && <span className="text-ink-faint"> until {g.expires_at.slice(0, 10)}</span>}
                      </span>
                      <button type="button" onClick={() => revokeM.mutate(g.id)}
                              className="text-[12px] text-danger hover:underline">revoke</button>
                    </div>
                  ))}
                  {grantsQ.data?.length === 0 && (
                    <p className="text-[12.5px] text-ink-faint">No grants here. Access, if any, comes from above.</p>
                  )}
                </div>
                <div className="mt-3 flex gap-2">
                  <input value={principalId} onChange={(e) => setPrincipalId(e.target.value)}
                         placeholder="principal id"
                         className="w-full rounded border border-line bg-paper px-2 py-1 font-mono text-[12px]" />
                  <select value={role} onChange={(e) => setRole(e.target.value as GrantRole)}
                          className="rounded border border-line bg-paper px-2 py-1 text-[13px]">
                    {ROLES.map((r) => <option key={r} value={r}>{r}</option>)}
                  </select>
                  <button type="button" onClick={() => grantM.mutate()}
                          disabled={!principalId.trim() || grantM.isPending}
                          className="rounded bg-ink px-3 py-1 text-[13px] font-medium text-paper disabled:opacity-40">
                    Grant
                  </button>
                </div>
                {(grantM.isError || revokeM.isError) && (
                  <p className="mt-2 text-[12.5px] text-danger">
                    {errText(grantM.isError ? grantM.error : revokeM.error)}
                  </p>
                )}
              </div>

              <div className="mt-4 rounded-lg border border-line bg-surface p-3">
                <p className="text-[13px] font-medium text-ink">Effective limits on this path</p>
                {preview && preview.binding.length > 0 && (
                  <div className="mt-2 space-y-1">
                    {preview.binding.map((b) => (
                      <p key={b.amount} className="text-[12.5px] text-ink">
                        <span className="font-medium">{b.amount}</span>
                        <span className="text-ink-faint"> binds at </span>
                        <span className="font-medium">{b.scope_name ?? b.scope_id}</span>
                        <span className="text-ink-faint"> with </span>
                        <span className="font-mono">{b.value}</span>
                      </p>
                    ))}
                  </div>
                )}
                {preview && preview.binding.length === 0 && (
                  <p className="mt-2 text-[12.5px] text-ink-faint">No scope-wide limits anywhere on this path.</p>
                )}
                <div className="mt-3 space-y-2">
                  {preview?.levels.map((lvl) => (
                    <div key={lvl.scope_id} className="rounded bg-surface-sunken px-2 py-1.5">
                      <p className="text-[12px] font-medium text-ink">
                        {lvl.name ?? lvl.scope_id} <span className="text-ink-faint">({lvl.kind.toLowerCase()})</span>
                      </p>
                      {lvl.rules.length === 0
                        ? <p className="text-[12px] text-ink-faint">no rules set here</p>
                        : lvl.rules.map((r) => (
                            <p key={r.id} className="text-[12px] text-ink-soft">
                              {r.amount} {r.value} per {r.window ?? "always"} - {r.action.toLowerCase()}
                              {r.subject !== "SCOPE" && ` (per ${r.subject.toLowerCase()})`}
                            </p>
                          ))}
                    </div>
                  ))}
                </div>
              </div>

              <div className="mt-4 rounded-lg border border-line bg-surface p-3">
                <p className="text-[13px] font-medium text-ink">Allowed models on this path</p>
                <p className="mt-0.5 text-[12px] text-ink-faint">
                  Composed by intersection: a level can only narrow what arrives from above.
                </p>

                {policyPreview && !policyPreview.unrestricted && (
                  <p className="mt-2 text-[12.5px] text-ink">
                    <span className="text-ink-faint">effective: </span>
                    {policyPreview.conflict_empty
                      ? <span className="text-danger">nothing survives - the levels conflict</span>
                      : <span className="font-mono text-[11.5px]">{policyPreview.value?.join(", ")}</span>}
                  </p>
                )}
                {policyPreview?.unrestricted && (
                  <p className="mt-2 text-[12.5px] text-ink-faint">
                    No allowed-models policy anywhere on this path.
                  </p>
                )}

                <div className="mt-2 space-y-1">
                  {policyPreview?.levels.map((lvl) => (
                    <div key={`${lvl.scope_id}-${lvl.subject_kind}`}
                         className="rounded bg-surface-sunken px-2 py-1.5">
                      <p className="text-[12px] font-medium text-ink">
                        {lvl.name ?? lvl.scope_id}
                        <span className="text-ink-faint"> ({(lvl.kind ?? "scope").toLowerCase()}
                          {lvl.subject_kind !== "SCOPE" && `, ${lvl.subject_kind.toLowerCase()}`})</span>
                        {lvl.binding && <span className="ml-1 text-[11px] text-accent-strong">restricts</span>}
                      </p>
                      <p className="font-mono text-[11px] text-ink-soft">{lvl.value.join(", ")}</p>
                      {lvl.removed.length > 0 && (
                        <p className="text-[11.5px] text-ink-faint">
                          removed here: {lvl.removed.join(", ")}
                        </p>
                      )}
                    </div>
                  ))}
                </div>

                <div className="mt-3 space-y-1">
                  {(policyQ.data ?? []).map((row) => (
                    <div key={row.id} className="flex items-center justify-between rounded bg-surface-sunken px-2 py-1">
                      <span className="text-[12px] text-ink">
                        <span className="text-ink-faint">{row.subject_kind.toLowerCase()} </span>
                        <span className="font-mono text-[11px]">{row.value.join(", ")}</span>
                      </span>
                      <button type="button" onClick={() => policyDeleteM.mutate(row.id)}
                              className="text-[12px] text-danger hover:underline">delete</button>
                    </div>
                  ))}
                </div>
                <div className="mt-2 flex gap-2">
                  <input value={models} onChange={(e) => setModels(e.target.value)}
                         placeholder="models, comma separated"
                         className="w-full rounded border border-line bg-paper px-2 py-1 font-mono text-[12px]" />
                  <button type="button" onClick={() => policyM.mutate()}
                          disabled={!models.trim() || policyM.isPending}
                          className="rounded bg-ink px-3 py-1 text-[13px] font-medium text-paper disabled:opacity-40">
                    Set
                  </button>
                </div>
                {(policyM.isError || policyDeleteM.isError) && (
                  <p className="mt-2 text-[12.5px] text-danger">
                    {errText(policyM.isError ? policyM.error : policyDeleteM.error)}
                  </p>
                )}

                {policyPreview && !policyPreview.enforced_on_request_path && (
                  <p className="mt-3 rounded border border-warn/40 bg-surface-sunken px-2 py-1.5 text-[12px] text-ink-soft">
                    Not yet enforced on live traffic: requests are still decided by the
                    four-level allow-list. This composition is what the data plane moves onto
                    next, and the server says so on the wire.
                  </p>
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
