import { useServerCollection } from "@/lib/useRegistryPage";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { ScopeBrowser } from "@/components/workspace/ScopeBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { AlertTriangle, FolderTree, Info, Trash2 } from "lucide-react";
import { ApiError } from "@/lib/api";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import {
  scopes, type GrantRole, type ScopeNode, type LimitsPreview, type PolicyPreview,
} from "@/lib/scopes";
import {
  ACTION_COPY, AMOUNT_LABEL, KIND_COPY, ROLE_COPY, SUBJECT_COPY, TERMS, WHAT_IS_A_SCOPE,
  isMoney, windowCopy,
} from "@/pages/admin/hierarchy/scopeCopy";

/**
 * Admin > Scope tree.
 *
 * <p><b>Two things were wrong, and the first one was not a design problem.</b>
 *
 * <p><b>The page did not render.</b> It used six colour classes with no matching token in
 * {@code index.css} - {@code bg-paper}, {@code bg-surface-sunken}, {@code bg-accent-soft},
 * {@code text-accent-strong}, {@code text-paper}, {@code border-line} - across some 28 uses. In
 * Tailwind v4 an unknown utility emits no CSS at all, so every card lost its border, every nested
 * panel its background, every badge its fill, and - worst - {@code bg-ink text-paper} put
 * near-black text on a near-black button, making the Create, Grant and Set labels invisible. The
 * tokens this design system actually has are ground / surface / hairline / ink / ink-soft /
 * ink-faint / primary / primary-deep / primary-wash / ok / warn / danger.
 *
 * <p><b>The page spoke only the wire's vocabulary.</b> REQUESTS, BLOCK, ROLLING 1 MINUTE, SCOPE,
 * "binds at", "composed by intersection", "principal id" - each precise, none self-explanatory, and
 * a reader who has not met the scope model could not get a foothold. The words now come from
 * {@code scopeCopy.ts}, translated from the Java enums rather than guessed, with the raw value
 * shown whenever the server sends something this page does not recognise.
 *
 * <p><b>The honesty item, promoted.</b> {@code enforced_on_request_path} is false until Arc D: the
 * tree is authorable here but the request path still decides by the older four-level allow-list.
 * That was a grey footnote at the bottom of the third card, below a fold, where a reader would
 * reasonably conclude these limits were live. It is now a banner at the top of the page, because
 * it changes what every number below it means.
 */

const ROLES: GrantRole[] = ["OWNER", "ADMIN", "DEVELOPER", "VIEWER"];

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
  const [models, setModels] = useState("");

  const rootQ = useQuery({ queryKey: ["scope-root"], queryFn: scopes.root });
  const grants=useServerCollection(["scope-grants",selected?.id],(page,size,search)=>scopes.grantPage(selected!.id,page,size,search),!!selected);
  const grantsQ=grants.query;
  const inherited=useServerCollection(["scope-rules",selected?.id],(page,size,search)=>scopes.rulePage(selected!.id,page,size,search),!!selected);
  const previewQ = useQuery({
    queryKey: ["scope-preview", selected?.id],
    queryFn: () => scopes.preview(selected!.id),
    enabled: !!selected,
  });
  const policies=useServerCollection(["scope-policy",selected?.id],(page,size,search)=>scopes.policyPage(selected!.id,page,size,search),!!selected);
  const policyQ=policies.query;
  const policyPreviewQ = useQuery({
    queryKey: ["scope-policy-preview", selected?.id],
    queryFn: () => scopes.policyPreview(selected!.id),
    enabled: !!selected,
  });
  // The "not enforced yet" flag is a property of the DEPLOYMENT, not of whatever is selected, so
  // it is read from the root as soon as there is a root. Gating the banner on a selection meant a
  // reader could survey the whole tree before being told none of it decides anything.
  const enforcementQ = useQuery({
    queryKey: ["scope-policy-preview", rootQ.data?.id],
    queryFn: () => scopes.policyPreview(rootQ.data!.id),
    enabled: !!rootQ.data,
  });

  const createM = useMutation({
    mutationFn: () => scopes.create(selected!.id, name.trim(), slug.trim()),
    onSuccess: (created) => {
      setName(""); setSlug("");
      setNotice(created.warnings?.length ? created.warnings[0] : null);
      qc.invalidateQueries({ queryKey: ["scope-children"] });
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
      <header className="mb-4">
        <PageTitle page="scopes" className="text-[23px] font-semibold tracking-tight text-ink">Scope tree</PageTitle>
        <p className="mt-1 max-w-[72ch] text-[13.5px] text-ink-soft">{WHAT_IS_A_SCOPE.lead}</p>
      </header>

      {/* The caveat that changes what every number on this page means, said before the numbers. */}
      {(policyPreview ?? enforcementQ.data)?.enforced_on_request_path === false && (
        <div data-testid="scope-not-enforced"
          className="mb-4 flex items-start gap-2.5 rounded-(--radius-card) border border-warn/45 bg-warn/[0.07] px-4 py-3">
          <AlertTriangle aria-hidden className="mt-0.5 size-4 flex-none text-[#8a6417]" />
          <p className="max-w-[74ch] text-[12.5px] leading-relaxed text-[#7a5a14]">
            <b className="font-semibold">Nothing on this page is deciding live traffic yet.</b>{" "}
            You can build the tree, hand out access and set limits here, and it is all really saved -
            but requests are still checked against the older four-level allow-list. The server
            reports this on the wire, and the page repeats it rather than letting these numbers look
            like they are in force.
          </p>
        </div>
      )}

      <section className="mb-4 flex items-start gap-3 rounded-(--radius-card) border border-hairline bg-surface/60 px-4 py-3.5">
        <FolderTree aria-hidden className="mt-0.5 size-4 flex-none text-primary-deep" />
        <div className="min-w-0 space-y-2">
          <p className="max-w-[74ch] text-[12.5px] leading-relaxed text-ink-soft">{WHAT_IS_A_SCOPE.body}</p>
          <p className="max-w-[74ch] text-[12.5px] leading-relaxed text-ink-soft">{WHAT_IS_A_SCOPE.inherit}</p>
        </div>
      </section>

      <div className="grid grid-cols-1 gap-5 lg:grid-cols-[minmax(320px,1fr)_minmax(420px,1.25fr)]">
        {/* ── the tree ── */}
        <div className="space-y-4">
          <section className="overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
            <header className="border-b border-hairline px-4 py-2.5">
              <h2 className="text-[13px] font-semibold text-ink">Your levels</h2>
              <p className="mt-0.5 text-[11.5px] text-ink-soft">Pick one to see who can reach it and what it is limited to.</p>
            </header>
            <div className="p-2">
              <ScopeBrowser value={selected?.id} onSelect={setSelected} />
            </div>
          </section>

          {selected && (
            <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
              <h2 className="text-[13px] font-semibold text-ink">Add a level under {selected.name}</h2>
              <p className="mt-0.5 max-w-[52ch] text-[11.5px] leading-relaxed text-ink-soft">
                {selected.kind === "PLATFORM"
                  ? "Directly under the platform, a new level is a tenant - a customer or business unit of its own."
                  : "Inside a tenant, a new level is a group. You choose where it sits; what KIND it is follows from that."}
              </p>
              <div className="mt-2.5 flex flex-wrap gap-2">
                <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Name"
                  aria-label="New level name"
                  className="min-w-0 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[13px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                <input value={slug} onChange={(e) => setSlug(e.target.value)} placeholder="short-name"
                  aria-label="New level slug"
                  className="w-40 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                <button type="button" onClick={() => createM.mutate()}
                  disabled={!name.trim() || !slug.trim() || createM.isPending}
                  className="rounded-(--radius-control) bg-primary px-3.5 py-1.5 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
                  {createM.isPending ? "Adding..." : "Add"}
                </button>
              </div>
              {createM.isError && <Refusal>{errText(createM.error)}</Refusal>}
              {notice && (
                <p className="mt-2 rounded-(--radius-control) bg-warn/10 px-2.5 py-1.5 text-[12px] text-[#7a5a14]">{notice}</p>
              )}
            </section>
          )}

          <ReadingGuide summary="New to this page? The words it uses, defined">
            {TERMS.map((t) => <Term key={t.term} label={t.term}>{t.means}</Term>)}
          </ReadingGuide>
        </div>

        {/* ── the selected level ── */}
        <div className="space-y-4">
          {!selected ? (
            <section data-testid="scope-empty"
              className="rounded-(--radius-card) border border-dashed border-hairline bg-surface/40 px-5 py-8 text-center">
              <FolderTree aria-hidden className="mx-auto size-5 text-ink-faint" />
              <p className="mt-2 text-[13px] font-medium text-ink">Pick a level on the left</p>
              <p className="mx-auto mt-1 max-w-[46ch] text-[12.5px] leading-relaxed text-ink-soft">
                You will see who has access to it, what it is allowed to spend, and which models it
                may use - each worked out across the whole chain from the top of the tree down to
                that level, not just the level itself.
              </p>
            </section>
          ) : (
            <>
              {/* ── access ── */}
              <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
                <h2 className="text-[13px] font-semibold text-ink">Who can reach {selected.name}</h2>
                <p className="mt-0.5 max-w-[58ch] text-[11.5px] leading-relaxed text-ink-soft">
                  Anyone listed here also reaches every level underneath it. People with access from
                  a level ABOVE are not shown - this is what was granted here specifically.
                </p>

                <div className="mt-2.5 space-y-1">
                  <CollectionBrowser collection={grants} label="scope grants" />
                  {grants.visible.map((g) => {
                    const doc = ROLE_COPY.find((r) => r.role === g.role);
                    const expired = g.expires_at != null && new Date(g.expires_at) < new Date();
                    return (
                      <div key={g.id}
                        className="flex items-start justify-between gap-3 rounded-(--radius-control) bg-surface px-2.5 py-2">
                        <span className="min-w-0">
                          <span className="text-[12.5px] font-medium text-ink">{g.role.toLowerCase()}</span>
                          <span className="text-[12.5px] text-ink-soft"> - {doc?.can}</span>
                          <span className="mt-0.5 block truncate font-data text-[11px] text-ink-faint">
                            {g.principal_id}
                            {g.expires_at && (
                              <span className={expired ? "text-danger" : undefined}>
                                {expired ? " - expired " : " - until "}{g.expires_at.slice(0, 10)}
                              </span>
                            )}
                          </span>
                        </span>
                        <button type="button" onClick={() => revokeM.mutate(g.id)}
                          aria-label={`Remove ${g.role} from ${g.principal_id}`}
                          className="flex-none rounded p-1 text-ink-faint transition-colors hover:bg-danger/10 hover:text-danger">
                          <Trash2 className="size-3.5" />
                        </button>
                      </div>
                    );
                  })}
                  {grantsQ.isSuccess && grants.count === 0 && (
                    <p className="rounded-(--radius-control) bg-surface px-2.5 py-2 text-[12.5px] text-ink-soft">
                      Nobody has been given access at this level. That does not mean nobody can reach
                      it - access granted higher up still applies.
                    </p>
                  )}
                </div>

                <div className="mt-3 flex flex-wrap gap-2">
                  <input value={principalId} onChange={(e) => setPrincipalId(e.target.value)}
                    placeholder="person's id" aria-label="Person to give access to"
                    className="min-w-0 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                  <select value={role} onChange={(e) => setRole(e.target.value as GrantRole)}
                    aria-label="Role"
                    className="rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[13px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
                    {ROLES.map((r) => <option key={r} value={r}>{r.toLowerCase()}</option>)}
                  </select>
                  <button type="button" onClick={() => grantM.mutate()}
                    disabled={!principalId.trim() || grantM.isPending}
                    className="rounded-(--radius-control) bg-primary px-3.5 py-1.5 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
                    {grantM.isPending ? "Giving..." : "Give access"}
                  </button>
                </div>
                {/* Without this, a 403 here is baffling: the rule is not "are you an admin" but
                    "is this at or below what YOU hold, on a path you are on". */}
                <p className="mt-2 flex items-start gap-1.5 text-[11.5px] leading-relaxed text-ink-faint">
                  <Info aria-hidden className="mt-0.5 size-3 flex-none" />
                  <span>
                    You can only give away what you already hold: a role no stronger than your own,
                    and only at a level you have access to. That is why this can refuse even when
                    you are an admin somewhere else.
                  </span>
                </p>
                {(grantM.isError || revokeM.isError) && (
                  <Refusal>{errText(grantM.isError ? grantM.error : revokeM.error)}</Refusal>
                )}
              </section>

              {/* ── limits ── */}
              <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
                <h2 className="text-[13px] font-semibold text-ink">What it is limited to</h2>
                <p className="mt-0.5 max-w-[58ch] text-[11.5px] leading-relaxed text-ink-soft">
                  Several levels can set the same kind of limit. The smallest declared scope-wide value
                  for each amount is shown first. Windows, conditions and counted subjects remain separate
                  constraints; browse the complete rule chain below to understand when each applies.
                </p>

                {preview && preview.binding.length > 0 && (
                  <div className="mt-2.5 space-y-1.5">
                    {preview.binding.map((b) => (
                      <div key={b.amount} data-testid={`scope-binding-${b.amount}`}
                        className="rounded-(--radius-control) border border-primary/35 bg-primary-wash/50 px-3 py-2">
                        <span className="text-[13px] font-semibold text-ink">
                          {AMOUNT_LABEL[b.amount] ?? b.amount}
                          {": "}
                          <span className="font-data">{isMoney(b.amount) ? `$${b.value}` : b.value}</span>
                        </span>
                        <span className="mt-0.5 block text-[11.5px] text-ink-soft">
                          set at <b className="font-medium text-ink">{b.scope_name ?? b.scope_id}</b>
                          {b.scope_name !== selected.name && " - a level above this one"}
                        </span>
                      </div>
                    ))}
                  </div>
                )}
                {preview && preview.binding.length === 0 && (
                  <p className="mt-2.5 rounded-(--radius-control) bg-surface px-2.5 py-2 text-[12.5px] text-ink-soft">
                    No limits are set anywhere on this chain, so nothing here is capped.
                  </p>
                )}

                <div data-testid="scope-path-levels" className="mt-3 space-y-2">
                  <h3 className="text-[12px] font-medium">Rules on this chain, nearest level first</h3>
                  <CollectionBrowser collection={inherited} label="inherited scope rules" />
                  {inherited.query.isError&&<QueryProblem title="Could not read inherited rules" onRetry={()=>void inherited.query.refetch()} />}
                  {inherited.visible.map(r=>{const w=windowCopy(r.window);const act=ACTION_COPY[r.action];return <p key={r.id} className="text-[12px] text-ink-soft">
                    <b>{r.scope_name}</b>: {AMOUNT_LABEL[r.amount]??r.amount} {isMoney(r.amount)?`$${r.value}`:r.value} <span title={w.hint??undefined}>{w.text}</span>
                    {act&&<> - {act.label} ({act.means})</>} {r.subject!=="SCOPE"&&SUBJECT_COPY[r.subject]}
                    {r.applies_when&&r.applies_when!=="{}"&&<span className="block break-all font-data">When: {r.applies_when}</span>}
                    {r.count_by&&<span className="block break-all font-data">Count by: {r.count_by}</span>}
                  </p>;})}
                </div>
              </section>

              {/* ── allowed models ── */}
              <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
                <h2 className="text-[13px] font-semibold text-ink">Which models it may use</h2>
                <p className="mt-0.5 max-w-[58ch] text-[11.5px] leading-relaxed text-ink-soft">
                  Each level can shorten the list it inherits, never extend it. What survives all the
                  way down is what this level can actually reach.
                </p>

                {policyPreview && !policyPreview.unrestricted && (
                  <div className="mt-2.5 rounded-(--radius-control) border border-primary/35 bg-primary-wash/50 px-3 py-2">
                    {policyPreview.conflict_empty ? (
                      <p className="text-[12.5px] font-medium text-danger">
                        No model survives: two levels allow lists with nothing in common, so this
                        level can use nothing at all.
                      </p>
                    ) : (
                      <>
                        <span className="text-[11.5px] text-ink-soft">This level can use</span>
                        <div className="mt-0.5 font-data text-[12px] text-ink">
                          <PolicyValues values={policyPreview.value??[]} label="effective allowed models" />
                        </div>
                      </>
                    )}
                  </div>
                )}
                {policyPreview?.unrestricted && (
                  <p className="mt-2.5 rounded-(--radius-control) bg-surface px-2.5 py-2 text-[12.5px] text-ink-soft">
                    No level on this chain restricts models, so every registered model is available.
                  </p>
                )}

                <PathLevels title="Where the list gets shortened">
                  {policyPreview?.levels.map((lvl) => (
                    <LevelRow key={`${lvl.scope_id}-${lvl.subject_kind}`}
                      name={lvl.name ?? lvl.scope_id} kind={lvl.kind ?? "SCOPE"}
                      tag={lvl.binding ? "narrows it here" : undefined}>
                      {lvl.value.length === 0
                        ? <p className="text-[11.5px] text-ink-faint">no list set here - passes through unchanged</p>
                        : <div className="font-data text-[11px] leading-relaxed text-ink-soft"><PolicyValues values={lvl.value} label={`${lvl.scope_id} allowed models`} /></div>}
                      {lvl.removed.length > 0 && (
                        <div className="mt-0.5 text-[11.5px] text-ink-faint">
                          dropped here: <span className="font-data"><PolicyValues values={lvl.removed} label={`${lvl.scope_id} removed models`} /></span>
                        </div>
                      )}
                    </LevelRow>
                  ))}
                </PathLevels>

                {policyQ.isSuccess && (
                  <div className="mt-3 space-y-1">
                    <p className="text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
                      Set at this level
                    </p>
                    <CollectionBrowser collection={policies} label="scope policies" />
                    {policies.visible.map((row) => (
                      <div key={row.id}
                        className="flex items-center justify-between gap-3 rounded-(--radius-control) bg-surface px-2.5 py-1.5">
                        <span className="min-w-0 truncate font-data text-[11.5px] text-ink">{row.subject_kind} {row.subject_id??""} / {row.key}</span>
                        <PolicyDetail scope={selected.id} id={row.id} />
                        <button type="button" onClick={() => policyDeleteM.mutate(row.id)}
                          aria-label="Remove this list"
                          className="flex-none rounded p-1 text-ink-faint transition-colors hover:bg-danger/10 hover:text-danger">
                          <Trash2 className="size-3.5" />
                        </button>
                      </div>
                    ))}
                  </div>
                )}

                <div className="mt-2.5 flex flex-wrap gap-2">
                  <input value={models} onChange={(e) => setModels(e.target.value)}
                    placeholder="gpt-4o-mini, claude-haiku-4-5" aria-label="Allowed models"
                    className="min-w-0 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
                  <button type="button" onClick={() => policyM.mutate()}
                    disabled={!models.trim() || policyM.isPending}
                    className="rounded-(--radius-control) bg-primary px-3.5 py-1.5 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
                    {policyM.isPending ? "Saving..." : "Restrict"}
                  </button>
                </div>
                {(policyM.isError || policyDeleteM.isError) && (
                  <Refusal>{errText(policyM.isError ? policyM.error : policyDeleteM.error)}</Refusal>
                )}
              </section>
            </>
          )}
        </div>
      </div>
    </div>
  );
}

/**
 * A server refusal, verbatim.
 *
 * <p>The page never rewords one: on this surface the tree is the only decider, so a 403 IS the
 * delegation rule speaking and a 400 names the slug collision, the tenant wall or the depth policy.
 * A reworded refusal is a second source of truth that drifts from the first.
 */
function Refusal({ children }: { children: React.ReactNode }) {
  return (
    <p role="alert" data-testid="scope-refusal"
      className="mt-2 rounded-(--radius-control) border border-danger/35 bg-danger/[0.07] px-2.5 py-1.5 text-[12px] text-danger">
      {children}
    </p>
  );
}

function PathLevels({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <div className="mt-3" data-testid="scope-path-levels">
      <p className="mb-1 text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">{title}</p>
      <div className="space-y-1">{children}</div>
    </div>
  );
}

function LevelRow({ name, kind, tag, children }: {
  name: string; kind: string; tag?: string; children: React.ReactNode;
}) {
  return (
    <div className="rounded-(--radius-control) border border-hairline bg-surface/70 px-2.5 py-1.5">
      <p className="flex flex-wrap items-center gap-1.5">
        <span className="text-[12px] font-medium text-ink">{name}</span>
        <span className="text-[11px] text-ink-faint">{KIND_COPY[kind]?.label.toLowerCase() ?? kind.toLowerCase()}</span>
        {tag && (
          <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
            {tag}
          </span>
        )}
      </p>
      <div className="mt-0.5">{children}</div>
    </div>
  );
}

function PolicyValues({values,label}:{values:string[];label:string}) {
  const c=useCollection(values,v=>v);
  return <span className="block"><CollectionBrowser collection={c} label={label}/><span className="block break-all">{c.visible.join(", ")}</span></span>;
}
function PolicyDetail({scope,id}:{scope:string;id:string}) {
  const [open,setOpen]=useState(false);
  const q=useQuery({queryKey:["scope-policy-entry",scope,id],queryFn:()=>scopes.policyEntry(scope,id),enabled:open});
  return <div><button type="button" className="text-[12px] underline" onClick={()=>setOpen(v=>!v)}>{open?"Hide values":"Inspect values"}</button>
  {open&&(q.isPending?<p role="status">Loading values...</p>:q.isError?<QueryProblem title="Could not read policy values" onRetry={()=>void q.refetch()}/>:<PolicyValues values={q.data.value} label={`${id} policy values`}/>)}</div>;
}
