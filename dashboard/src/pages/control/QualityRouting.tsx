import { LocalReview } from "@/components/workspace/LocalReview";
import { useServerCollection } from "@/lib/useRegistryPage";
import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useAuth } from "@/auth/AuthContext";
import { ApiError } from "@/lib/api";
import { microsToUsd, quality, type PolicyPreview, type QualityEpoch, type QualityProfileStatus } from "@/lib/quality";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";

/**
 * Quality-guarded routing: what is enforced, on what evidence, what it cost, and the versioned policy.
 *
 * The page never shows a model as good without evidence: no qualified model reads "quality unknown", a baseline
 * without evidence reads "baseline unqualified", stale evidence reads "stale", and an auxiliary amount that was never
 * observed reads "unknown", never $0. Promotion is always preceded by a server preview; rollback says what it will
 * drop. The server authorizes every call in its handler; this page only hides what the role cannot do.
 */
export default function QualityRouting() {
  const { me } = useAuth();
  const allowed = me?.role === "ADMIN";
  const status = useQuery({ queryKey: ["quality-status"], queryFn: quality.status, enabled: allowed });
  const versions = useServerCollection(["quality-versions"], quality.versionPage, allowed && !!status.data?.enabled);
  const epochs = useServerCollection(["quality-epochs"], quality.epochPage, allowed && !!status.data?.enabled);
  const aux = useQuery({ queryKey: ["quality-aux"], queryFn: quality.auxiliary, enabled: allowed && !!status.data?.enabled });
  const audit = useQuery({ queryKey: ["quality-audit"], queryFn: quality.audit, enabled: allowed && !!status.data?.enabled });

  if (!allowed) return <p role="alert">Quality routing requires a gateway administrator.</p>;

  return <div className="space-y-6">
    <header>
      <PageTitle page="quality">Quality routing</PageTitle>
      <p className="text-sm text-ink-soft">Serve cheaper models only where evaluated evidence supports them, and see exactly why.</p>
    </header>
    {status.isLoading && <QueryLoading label="Reading quality routing status..." />}
    {status.isError && <QueryProblem title="Could not load quality routing status" stale={!!status.data} onRetry={() => void status.refetch()} />}
    {status.data && <StatusBanner s={status.data} />}
    {status.data?.enabled && status.data.policy_loaded && <Profiles profiles={status.data.profiles} />}
    {status.data?.enabled && status.data.cascade && <CascadeCard c={status.data.cascade} />}
    {status.data?.enabled && <>
      <section className="grid gap-4 md:grid-cols-2">
        <AccountCard q={aux} />
        <AuditCard q={audit} />
      </section>
      <Epochs collection={epochs} />
      <Versions collection={versions} active={status.data.policy_version ?? null} />
      <Draft active={status.data.policy_version ?? null} />
    </>}
    <p className="text-xs text-ink-faint">Experimental. Qualification covers the recorded task distribution, rubric and pipeline; it is not a per-answer guarantee.</p>
  </div>;
}

function StatusBanner({ s }: { s: import("@/lib/quality").QualityStatus }) {
  if (!s.enabled) {
    return <p role="status" className="rounded-xl border border-hairline bg-white p-4 text-sm">
      Quality-guarded routing is off on this gateway (pointsman.quality.enabled=false). Nothing on this page is enforced, and a group that names the strategy refuses to start.
    </p>;
  }
  if (!s.policy_loaded) {
    return <p role="alert" className="rounded-xl border border-danger p-4 text-sm text-danger">
      No quality policy is loaded{s.last_problem ? ` (${s.last_problem})` : ""}. Groups using quality-guarded refuse every request (503 quality_policy_unavailable) until a policy is promoted.
    </p>;
  }
  return <div className="rounded-xl border border-hairline bg-white p-4 text-sm">
    <p>Policy version <span className="font-data">{s.policy_version}</span>, expires {s.policy_expires_at}.</p>
    {s.policy_expired && <p role="alert" className="mt-2 text-danger">The policy has expired: every quality group now serves its declared baseline, and no model counts as qualified.</p>}
    {s.last_problem && <p className="mt-2 text-ink-soft">Last refresh problem: {s.last_problem} (the held version stays in force until it expires).</p>}
  </div>;
}

const SELECTION: Record<string, string> = {
  cheapest: "the lowest declared price.",
  bandit: "a bandit that learns inside the qualified set.",
  cost: "the lowest observed cost per completed call, the baseline included.",
};

function Profiles({ profiles }: { profiles?: QualityProfileStatus[] }) {
  const remote=useServerCollection(["quality-profiles"],quality.profilePage,profiles==null,10);
  const local = useCollection(profiles??[], p => `${p.id} ${p.group} ${p.rubric} ${p.qualified.map(q => q.model).join(" ")}`, 10);
  const collection=profiles==null?remote:local;
  return <section className="space-y-3">
    <h2 className="font-semibold">Task profiles</h2>
    {profiles==null&&<Button size="sm" variant="outline" onClick={()=>void remote.query.refetch()}>Refresh profiles</Button>}
    <CollectionBrowser collection={collection} label="quality profiles" placeholder="Search profile, group, rubric or model" />
    {profiles==null&&remote.query.isError&&<QueryProblem title="Could not read quality profiles" onRetry={()=>void remote.query.refetch()}/>}
    {profiles==null&&remote.pending&&<p role="status">Reading quality profiles...</p>}
    {collection.count===0&&!(profiles==null&&remote.pending)&&<p role="status">{collection.search.trim()?"No quality profile matches this search.":"The active policy has no profiles. Every quality group refuses (no_profile)."}</p>}
    {collection.visible.map(p => <Profile key={p.id} p={p} />)}
  </section>;
}

function Profile({ p }: { p: QualityProfileStatus }) {
  const local=useCollection(p.qualified,q=>`${q.model} ${q.model_version} ${q.state}`);
  const remote=useServerCollection(["qualified-models",p.id,p.policy_version],(page,size,search)=>quality.qualifiedPage(p.id,p.policy_version!,page,size,search),p.policy_version!=null);
  const qualified=p.policy_version==null?local:remote;
  const baseline=useCollection(p.baseline_chain,m=>m);
  return <article key={p.id} className="rounded-2xl border border-hairline bg-white p-5" aria-label={`profile ${p.id}`}>
      <div className="flex flex-wrap items-center gap-2">
        <h3 className="font-data text-sm">{p.id}</h3>{p.policy_version!=null&&<span className="text-xs text-ink-faint">profile snapshot v{p.policy_version}</span>}
        <span className="text-xs text-ink-soft">group {p.group}, rubric {p.rubric}, task source {p.task_source}</span>
        {p.default_for_group && <Badge variant="neutral">default for group</Badge>}
      </div>
      <p className="mt-2 text-sm">Baseline: <span className="font-data">{baseline.visible.join(" then ")}</span>{" "}
        <Badge variant="neutral">operator baseline</Badge>{" "}
        {p.baseline_evidence === "baseline_unqualified" && <Badge variant="warn">baseline unqualified</Badge>}
      </p>
      {p.baseline_chain.length>25&&<CollectionBrowser collection={baseline} label={`baseline order for ${p.id}`}/>}
      <p className="text-xs text-ink-soft">Applies to {p.orgs === "all" ? "every organization" : `${p.orgs.length} organization(s)`}; exploration {p.exploration_epsilon === 0 ? "off" : `${(p.exploration_epsilon * 100).toFixed(0)}% inside the qualified set`}.</p>
      {p.selection && <p data-testid={`selection-${p.id}`} className="mt-1 text-xs text-ink-soft">
        Choosing among qualified models: <span className="font-data text-ink">{p.selection}</span> - {SELECTION[p.selection]}
        {p.feedback_floor != null && <> Feedback floor <span className="font-data text-ink">{p.feedback_floor.toFixed(2)}</span>: a model whose quality labels confidently fall below it stops being chosen.</>}
      </p>}
      {(p.qualified_total??p.qualified.length) === 0
        ? <p role="status" className="mt-3 text-sm">No qualified model: <strong>quality unknown</strong>. Every request is served by the baseline.</p>
        : p.policy_version!=null&&remote.query.isError?<QueryProblem title="Could not read qualified models; refresh profiles if the policy changed" onRetry={()=>void remote.query.refetch()}/>: <div className="overflow-x-auto"><CollectionBrowser collection={qualified} label={`qualified models for ${p.id}`} /><table className="console-table mt-3 w-full text-left text-xs"><thead><tr><th>Model</th><th>Version</th><th>Evidence</th><th>Expires</th><th>Epoch</th></tr></thead>
          <tbody>{qualified.visible.map(q => <tr key={q.model} className="border-t border-hairline">
            <td className="font-data">{q.model}</td><td className="font-data">{q.model_version}</td>
            <td>{q.state === "qualified" ? <Badge variant="ok">qualified</Badge> : <Badge variant="warn">stale</Badge>}</td>
            <td>{q.evidence_expires_at}</td><td className="font-data">{q.epoch_id.slice(0, 8)}</td></tr>)}</tbody></table></div>}
    </article>;
}

type Q<T> = { data?: T; isLoading: boolean; isError: boolean; refetch: () => unknown };

function CascadeCard({ c }: { c: import("@/lib/quality").CascadeStatus }) {
  return <section className="rounded-2xl border border-hairline bg-white p-5 text-sm" aria-label="cascade">
    <h2 className="font-semibold">Cascade</h2>
    {!c.enabled
      ? <p className="mt-2">Off: answers are served as routed, with no extra check.</p>
      : <div className="mt-2 space-y-1">
        <p>Groups <span className="font-data">{c.groups.join(", ")}</span> hold each answer until verifier <span className="font-data">{c.verifier}</span> accepts it, with at most one escalation to the baseline.</p>
        <p><Badge variant="warn">format check only</Badge> An accepted answer has the right shape, not necessarily the right content. It is never counted as quality evidence.</p>
      </div>}
    <p className="mt-2 text-xs text-ink-soft">Semantic verification (checking content against trusted task context) is not implemented.</p>
  </section>;
}

function AccountCard({ q }: { q: Q<import("@/lib/quality").AuxStatus> }) {
  return <section className="rounded-2xl border border-hairline bg-white p-5" aria-label="operator account">
    <h2 className="font-semibold">Evaluation spend (operator account)</h2>
    {q.isLoading && <QueryLoading label="Reading the operator account..." />}
    {q.isError && <QueryProblem title="Could not load the operator account" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && !q.data.enabled && <p className="mt-2 text-sm">{q.data.state ?? "Disabled: no auxiliary attempt is admitted."}</p>}
    {q.data?.enabled && q.data.fenced && <p role="alert" className="mt-2 text-sm text-danger">Fenced: an attempt cost more than its admitted bound ({q.data.fence_reason}). No further attempt is admitted until an operator clears the fence.</p>}
    {q.data?.enabled && <dl className="mt-2 grid grid-cols-2 gap-1 text-sm">
      <dt>Calls</dt><dd className="font-data">{q.data.calls_used} of {q.data.max_calls}</dd>
      <dt>Spent</dt><dd className="font-data">{microsToUsd(q.data.spent_micros)}</dd>
      <dt>Reserved</dt><dd className="font-data">{microsToUsd(q.data.reserved_micros)}</dd>
      <dt>Unknown exposure</dt><dd className="font-data">{microsToUsd(q.data.unknown_exposure_micros)} (possibly billed, not yet reconciled)</dd>
      <dt>Ceiling</dt><dd className="font-data">{microsToUsd(q.data.max_spend_micros_including_reserved_and_unknown)}</dd>
      <dt>Per attempt</dt><dd className="font-data">up to {microsToUsd(q.data.max_attempt_micros)} (each attempt reserves its own estimated bound)</dd>
      <dt>Supported</dt><dd>plain text chat to {(q.data.bounded_adapters ?? []).join(", ") || "no adapter"}; anything else is refused before sending. The bound is an estimate, not a hard limit: an overrun fences the account.</dd>
      <dt>Billed to</dt><dd>{q.data.billing_owner}, never a tenant</dd>
    </dl>}
  </section>;
}

function AuditCard({ q }: { q: Q<import("@/lib/quality").AuditStatus> }) {
  return <section className="rounded-2xl border border-hairline bg-white p-5" aria-label="audit lane">
    <h2 className="font-semibold">Audit lane</h2>
    {q.isLoading && <QueryLoading label="Reading the audit lane..." />}
    {q.isError && <QueryProblem title="Could not load the audit lane" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && !q.data.enabled && <p className="mt-2 text-sm">Off: no responses are selected for assessment.</p>}
    {q.data?.enabled && <div className="mt-2 text-sm">
      <p>Selecting {(q.data.sample_rate * 100).toFixed(1)}% of responses before their outcome is known.</p>
      <p className="text-xs text-ink-soft">Dropped under load on this instance since it started: {q.data.dropped_since_process_start ?? "unknown"}.</p>
      <ul className="mt-2 text-xs">{Object.entries(q.data.jobs_by_status).map(([k, v]) => <li key={k}>{k}: <span className="font-data">{v}</span></li>)}</ul>
      {Object.keys(q.data.jobs_by_status).length === 0 && <p className="text-xs">No selections recorded yet.</p>}
    </div>}
  </section>;
}

function Epochs({ collection }: { collection: ReturnType<typeof useServerCollection<{ items: import("@/lib/quality").QualityEpoch[]; total: number }>> }) {
  const q = collection.query;
  return <section className="space-y-2">
    <h2 className="font-semibold">Evaluation epochs</h2>
    <CollectionBrowser collection={collection} label="evaluation epochs" placeholder="Search profile or epoch ID" />
    <p className="text-xs text-ink-soft">One sealed batch per epoch. Failed and incomplete epochs stay listed; a re-specified corpus can never promote.</p>
    {q.isLoading && <QueryLoading label="Reading epochs..." />}
    {q.isError && <QueryProblem title="Could not load epochs" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && !collection.pending && collection.visible.length === 0 && <p role="status">No evaluation epochs match this view. This is not a quality verdict.</p>}
    {q.data && collection.visible.length > 0 && <div className="overflow-x-auto"><table className="console-table w-full text-left text-xs"><thead><tr><th>Profile</th><th>Status</th><th>Result</th><th>Latency gate</th><th>Flags</th><th>Registered</th></tr></thead>
      <tbody>{collection.visible.map(e => <tr key={e.id} className="border-t border-hairline">
        <td className="font-data">{e.profile_id}</td><td>{e.status}</td><td>{e.result_status ?? "awaiting batch"}</td>
        <td className="font-data"><EpochLatency epoch={e} /></td>
        <td>{e.illustrative && <Badge variant="warn">illustrative</Badge>} {e.respecified_after_look && <Badge variant="danger">re-specified after a look</Badge>}</td>
        <td>{e.registered_at}</td></tr>)}</tbody></table></div>}
  </section>;
}

function EpochLatency({ epoch }: { epoch: QualityEpoch }) {
  const [opened,setOpened] = useState(false);
  const q = useQuery({ queryKey: ["quality-epoch-detail",epoch.id], queryFn: () => quality.epoch(epoch.id), enabled: opened, retry: false });
  const value = q.data ?? epoch;
  return <span data-testid={`latency-gate-${epoch.id}`}>
    {value.latency_gate !== undefined ? value.latency_gate_status === "unknown" ? "unknown" : latencyGate(value.latency_gate)
      : <Button size="sm" variant="outline" disabled={q.isFetching} onClick={() => { setOpened(true); if (opened) void q.refetch(); }}>{q.isError ? "Retry latency gate" : "Inspect latency gate"}</Button>}
    {q.isError && <span role="alert"> Could not read epoch detail.</span>}
  </span>;
}

/** The spec's latency gate in one line: "p95 <= 1.25x baseline, <= 3000 ms", or "none". */
function latencyGate(g: QualityEpoch["latency_gate"]): string {
  if (!g) return "none";
  const q = g.quantile != null ? `p${Math.round(g.quantile * 100)}` : "tail";
  const parts = [g.ratio_max != null ? `<= ${g.ratio_max}x baseline` : null, g.max_ms != null ? `<= ${g.max_ms} ms` : null]
    .filter(Boolean);
  return parts.length ? `${q} ${parts.join(", ")}` : "none";
}

function errorText(e: unknown): string {
  return e instanceof ApiError ? `${e.code ?? e.status}: ${e.message}` : String(e);
}

function Versions({ collection, active }: { collection: ReturnType<typeof useServerCollection<{ items: import("@/lib/quality").PolicyVersion[]; total: number }>>; active: number | null }) {
  const q = collection.query;
  const qc = useQueryClient();
  const [target, setTarget] = useState<number | null>(null);
  const [reason, setReason] = useState("");
  const [dropExpired, setDropExpired] = useState(false);
  const rollback = useMutation({
    mutationFn: () => quality.rollback(target!, active, dropExpired, reason),
    onSuccess: () => { setTarget(null); setReason(""); void qc.invalidateQueries(); },
  });
  return <section className="space-y-2">
    <h2 className="font-semibold">Policy versions</h2>
    <CollectionBrowser collection={collection} label="policy versions" placeholder="Search version, reason or author" />
    {q.isLoading && <QueryLoading label="Reading versions..." />}
    {q.isError && <QueryProblem title="Could not load versions" stale={!!q.data} onRetry={() => void q.refetch()} />}
    {q.data && !collection.pending && collection.visible.length === 0 && <p role="status">No policy versions match this view.</p>}
    {q.data && collection.visible.length > 0 && <div className="overflow-x-auto"><table className="console-table w-full text-left text-xs"><thead><tr><th>Version</th><th>Status</th><th>Reason</th><th>By</th><th /></tr></thead>
      <tbody>{collection.visible.map(v => <tr key={v.version} className="border-t border-hairline">
        <td className="font-data">{v.version}{v.rollback_of ? ` (from ${v.rollback_of})` : ""}</td><td>{v.status}</td><td>{v.reason}</td><td>{v.created_by}</td>
        <td>{v.status !== "ACTIVE" && <Button variant="outline" onClick={() => setTarget(v.version)}>Roll back to {v.version}</Button>}</td></tr>)}</tbody></table></div>}
    {target !== null && <div role="dialog" aria-label="confirm rollback" className="rounded-xl border border-hairline bg-white p-4 text-sm">
      <p>Create a new version from version {target}. Its evidence is re-checked today: expired evidence or a changed registry row refuses the rollback unless you drop those entries.</p>
      <label className="mt-2 block">Reason <input aria-label="rollback reason" className="ml-2 border px-2" value={reason} onChange={e => setReason(e.target.value)} /></label>
      <label className="mt-2 block"><input type="checkbox" checked={dropExpired} onChange={e => setDropExpired(e.target.checked)} /> Drop entries whose evidence expired or drifted</label>
      <div className="mt-3 flex gap-2"><Button disabled={!reason.trim() || rollback.isPending} onClick={() => rollback.mutate()}>Confirm rollback</Button><Button variant="outline" onClick={() => setTarget(null)}>Cancel</Button></div>
      {rollback.isError && <p role="alert" className="mt-2 text-danger">{errorText(rollback.error)}</p>}
    </div>}
  </section>;
}

function Draft({ active }: { active: number | null }) {
  const qc = useQueryClient();
  const [text, setText] = useState("");
  const [reason, setReason] = useState("");
  const [preview, setPreview] = useState<PolicyPreview | null>(null);
  const [parseError, setParseError] = useState<string | null>(null);
  const runPreview = useMutation({
    mutationFn: (draft: unknown) => quality.preview(draft),
    onSuccess: p => setPreview(p),
  });
  const promote = useMutation({
    mutationFn: () => quality.promote(JSON.parse(text), active, reason),
    onSuccess: () => { setPreview(null); setReason(""); void qc.invalidateQueries(); },
  });
  const onPreview = () => {
    setPreview(null);
    try { setParseError(null); runPreview.mutate(JSON.parse(text)); }
    catch { setParseError("The draft is not valid JSON."); }
  };
  return <section className="space-y-2 rounded-2xl border border-hairline bg-white p-5" aria-label="policy draft">
    <h2 className="font-semibold">Draft a policy (advanced)</h2>
    <p className="text-xs text-ink-soft">Name each qualified model with the epoch that qualified it. The server binds the registry digest, spec hash and evidence expiry; a draft cannot assert them.</p>
    <textarea aria-label="policy draft json" className="h-40 w-full border p-2 font-data text-xs" value={text} onChange={e => { setText(e.target.value); setPreview(null); }} />
    <Button variant="outline" onClick={onPreview} disabled={!text.trim() || runPreview.isPending}>Preview against version {active ?? "none"}</Button>
    {parseError && <p role="alert" className="text-danger">{parseError}</p>}
    {runPreview.isError && <p role="alert" className="text-danger">{errorText(runPreview.error)}</p>}
    {preview && <div aria-label="preview result" className="text-sm">
      <p>{preview.valid ? "The draft is valid." : "The draft cannot be promoted:"}</p>
      <LocalReview rows={preview.errors} label="promotion errors" describe={(e) => ({ id: e, text: e, blocking: true })}>{e => <p className="text-danger">{e}</p>}</LocalReview>
      <LocalReview rows={preview.warnings} label="promotion warnings" describe={w => ({ id: w, text: w })}>{w => <p className="text-ink-soft">{w}</p>}</LocalReview>
      <LocalReview rows={Object.entries(preview.diff)} label="promotion profiles" describe={([id,d]) => ({ id, text: id, operation: d.new_profile ? "new" : "update" })}>{([id,d]) => <div className="border-t border-hairline py-2">
        <p>{id}: baseline {d.baseline}{d.baseline_changed ? " (changed)" : ""}; qualifies {d.added_qualified.length}; removes {d.removed_qualified.length}.</p>
        <details><summary className="cursor-pointer text-primary-deep">Review models for {id}</summary><LocalReview rows={[...d.added_qualified.map(model => ({ model, op: "add" })), ...d.removed_qualified.map(model => ({ model, op: "remove" }))]} label={`models for ${id}`} describe={r => ({ id: `${r.op}:${r.model}`, text: r.model, operation: r.op })}>{r => <p className="break-all">{r.op}: {r.model}</p>}</LocalReview></details>
      </div>}</LocalReview>
      <label className="mt-2 block">Reason <input aria-label="promotion reason" className="ml-2 border px-2" value={reason} onChange={e => setReason(e.target.value)} /></label>
      <Button className="mt-2" disabled={!preview.valid || preview.errors.length > 0 || !reason.trim() || promote.isPending} onClick={() => promote.mutate()}>Promote as the next version</Button>
      {promote.isError && <p role="alert" className="mt-2 text-danger">{errorText(promote.error)}</p>}
    </div>}
  </section>;
}
