import { useEffect, useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { useAuth } from '@/auth/AuthContext';
import { api } from '@/lib/api';
import { Button } from '@/components/ui/button';
import { PageTitle } from '@/components/workspace/PageTitle';
import { QueryProblem, QueryLoading } from '@/components/observe/QueryStatus';
import { assess, parseInput, parseJson, parseReadiness, parseWorkload, MAX_INPUT_BYTES } from '@/lib/capacity/advisor';
import type { Input, Workload } from '@/lib/capacity/advisor';
import { renderReport } from '@/lib/capacity/html';
import catalog from '@/lib/capacity/catalog.json';
import { assessMeasurement } from '@/lib/capacity/measurement';
import type { MeasurementAssessment } from '@/lib/capacity/measurement';
import { configurationProposal } from '@/lib/capacity/proposal';

function download(name: string, contents: string, type = 'application/json') {
  const url = URL.createObjectURL(new Blob([contents], { type }));
  const link = document.createElement('a'); link.href = url; link.download = name; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
const fieldClass = 'rounded-control border border-hairline bg-ground px-3 py-2 w-full focus:outline-2 focus:outline-primary';

export default function CapacityTuning() {
  const { me } = useAuth();
  const query = useQuery({ queryKey: ['capacity-readiness'], queryFn: () => api<unknown>('/admin/control/operational-readiness'),
    enabled: me?.role === 'ADMIN', refetchOnWindowFocus: false, retry: false });
  const [imported, setImported] = useState<Input | null>(null);
  const [workload, setWorkload] = useState<Workload | undefined>();
  const [error, setError] = useState('');
  const [measured, setMeasured] = useState<MeasurementAssessment | null>(null);
  const [proposal, setProposal] = useState<ReturnType<typeof configurationProposal> | null>(null);
  const [now, setNow] = useState(() => new Date().toISOString());
  useEffect(() => { const id = setInterval(() => setNow(new Date().toISOString()), 30000); return () => clearInterval(id); }, []);
  const parsed = useMemo(() => {
    try {
      const base = imported ?? (query.data ? { schemaVersion: 1 as const, readiness: parseReadiness(query.data) } : null);
      return { input: base ? parseInput({ ...base, ...(workload ? { workload } : {}) }) : null, error: '' };
    } catch { return { input: null, error: 'The snapshot does not match the supported operational schema. Export a fresh snapshot from this gateway.' }; }
  }, [imported, query.data, workload]);
  const report = useMemo(() => parsed.input ? assess(parsed.input, now) : null, [parsed.input, now]);

  if (me?.role !== 'ADMIN') return <p role="alert">Capacity tuning requires a gateway administrator.</p>;
  async function importFile(file?: File) {
    if (!file) return;
    try {
      if (file.size > MAX_INPUT_BYTES) throw new Error('Use an inspection file no larger than 1 MiB.');
      const next = parseInput(parseJson(await file.text()));
      setImported(next); setWorkload(next.workload); setNow(new Date().toISOString()); setError('');
    } catch { setError('Cannot read this inspection. Use capacity schema version 1, valid UTC timestamps and a file no larger than 1 MiB. The previous inspection is unchanged.'); }
  }
  async function importEvidence(file: File | undefined, kind: 'measurement' | 'proposal') {
    if (!file) return;
    try {
      if(file.size > MAX_INPUT_BYTES) throw new Error('File too large');
      const raw=parseJson(await file.text());
      if(kind==='measurement') setMeasured(assessMeasurement(raw));
      else setProposal(configurationProposal(raw));
      setError('');
    } catch { setError('Cannot use this file. Required evidence or supported configuration values are missing or invalid. Previous results are unchanged.'); }
  }
  function describe(form: HTMLFormElement) {
    try {
      const f = new FormData(form);
      const n = (name: string) => { const v = f.get(name); if (typeof v !== 'string' || !v.trim()) throw new Error('Missing field'); return Number(v); };
      const share = n('streamShare') / 100;
      setWorkload(parseWorkload({ targetRps: n('targetRps'), classes: [
        { name: 'Synchronous', share: 1 - share, meanGatewayHoldSeconds: n('syncHold') },
        { name: 'Streaming', share, meanGatewayHoldSeconds: n('streamHold') },
      ], desiredFirstTokenMs: n('ttft'), desiredSyncCompletionMs: n('syncGoal') }));
      setNow(new Date().toISOString()); setError('');
    } catch { setError('Enter positive rate, holding times and latency goals, with streaming share from 0 to 100.'); }
  }
  return <div className="space-y-6">
    <PageTitle page="capacity">Capacity &amp; tuning</PageTitle>
    <p className="text-sm text-ink-soft max-w-3xl">Understand the limits of your deployment before changing them. This advisor reads existing observations and your workload assumptions. It does not send requests, change settings or certify a safe request rate.</p>
    <div className="collection-toolbar flex flex-wrap gap-3 items-center">
      <Button type="button" variant="outline" onClick={() => { setImported(null); setError(''); setNow(new Date().toISOString()); void query.refetch(); }}>Read current configuration</Button>
      <label className="text-sm">Import CLI inspection <input aria-label="Import capacity inspection" className="block text-xs mt-1 max-w-64" type="file" accept="application/json,.json" onChange={e => { void importFile(e.target.files?.[0]); e.target.value = ''; }} /></label>
      <p className="text-xs text-ink-soft">{imported ? 'Imported observation; source identity is operator supplied.' : 'Current instance; administrator-only GET.'}</p>
    </div>
    {(error || parsed.error) && <p role="alert" className="text-danger">{error || parsed.error}</p>}
    {!imported && query.isPending && <QueryLoading label="Reading current settings..." />}
    {!imported && query.isError && <QueryProblem title="Capacity observations unavailable" onRetry={() => void query.refetch()} />}
    <section className="space-y-3" aria-labelledby="workload-title">
      <h2 id="workload-title" className="text-lg font-semibold">Describe the workload</h2>
      <p className="text-sm text-ink-soft max-w-3xl">Use average server-side slot-holding times, not a deliberately slow reader's total download time. These inputs are assumptions until measured. Bursts, token sizes, feature costs and provider quotas need validation too.</p>
      <form className="grid gap-4 md:grid-cols-2 lg:grid-cols-3" onSubmit={e => { e.preventDefault(); describe(e.currentTarget); }}>
        <label className="text-sm flex flex-col justify-end gap-1">Target requests / second<input className={fieldClass} name="targetRps" type="number" min="0.001" max="1000000" step="any" required placeholder="For example, 50" /></label>
        <label className="text-sm flex flex-col justify-end gap-1">Streaming share (%)<input className={fieldClass} name="streamShare" type="number" min="0" max="100" step="any" required placeholder="For example, 20" /></label>
        <label className="text-sm flex flex-col justify-end gap-1">Mean synchronous hold (s)<input className={fieldClass} name="syncHold" type="number" min="0.000001" max="86400" step="any" required placeholder="For example, 0.5" /></label>
        <label className="text-sm flex flex-col justify-end gap-1">Mean streaming hold (s)<input className={fieldClass} name="streamHold" type="number" min="0.000001" max="86400" step="any" required placeholder="For example, 10" /></label>
        <label className="text-sm flex flex-col justify-end gap-1">First-token goal (ms)<input className={fieldClass} name="ttft" type="number" min="1" max="86400000" required placeholder="For example, 2000" /></label>
        <label className="text-sm flex flex-col justify-end gap-1">Sync completion goal (ms)<input className={fieldClass} name="syncGoal" type="number" min="1" max="86400000" required placeholder="For example, 3000" /></label>
        <div className="col-span-full"><Button type="submit" disabled={!parsed.input}>Review assumptions</Button></div>
      </form>
    </section>
    {report && parsed.input && <>
      <section className="border-l-4 border-primary pl-4 space-y-2" aria-labelledby="assessment-title">
        <h2 id="assessment-title" className="text-lg font-semibold">{report.state === 'BLOCKED' ? 'Resolve blockers before calibration' : report.state === 'INSUFFICIENT_DATA' ? 'More evidence is needed' : 'Ready to draft a measurement plan'}</h2>
        <p className="text-sm">Maximum safe request rate: <strong>not measured</strong>. Assumed mean occupancy: <strong>{report.averageSlots === null ? 'unknown' : `${report.averageSlots.toFixed(2)} slots`}</strong>.</p>
        <p className="text-xs text-ink-soft">Snapshot {parsed.input.readiness.observedAt}. This is configuration advice, not a workload pass.</p>
        {parsed.input.hardware && <p className="text-xs">Hardware scope: {parsed.input.hardware.scope}. CPU limit: {parsed.input.hardware.cpuLimit ?? 'unknown'}. Memory limit: {parsed.input.hardware.memoryLimitBytes === null ? 'unknown' : `${(parsed.input.hardware.memoryLimitBytes / 2 ** 30).toFixed(2)} GiB`}. Disk free: {parsed.input.hardware.availableDiskBytes === null ? 'unknown' : `${(parsed.input.hardware.availableDiskBytes / 2 ** 30).toFixed(2)} GiB`}.</p>}
      </section>
      <section aria-labelledby="recommendations-title">
        <h2 id="recommendations-title" className="text-lg font-semibold mb-3">Recommended next steps</h2>
        {report.findings.map((finding, i) => <details key={finding.id} open={i < 3} className="border-t border-hairline py-3">
          <summary className="cursor-pointer font-medium focus-visible:outline-2 focus-visible:outline-primary">{finding.title} <span className={`text-xs ml-2 ${finding.severity === 'blocker' ? 'text-danger' : 'text-ink-soft'}`}>{finding.severity === 'blocker' ? 'Blocker' : finding.severity === 'measure' ? 'Measure first' : 'Note'}</span></summary>
          <div className="max-w-3xl pl-4 pt-2 space-y-2 text-sm"><p>{finding.evidence}</p><p>{finding.action}</p><p className="text-ink-soft">Tradeoff: {finding.tradeoff}</p></div>
        </details>)}
      </section>
      <div className="flex flex-wrap gap-3">
        <Button variant="outline" onClick={() => download('capacity-inspection.json', JSON.stringify(parsed.input, null, 2))}>Export inspection</Button>
        <Button variant="outline" onClick={() => download('capacity-assessment.json', JSON.stringify(report, null, 2))}>Export assessment</Button>
        <Button variant="outline" onClick={() => download('capacity-report.html', renderReport(report), 'text/html')}>Download readable report</Button>
      </div>
      <section className="collection-toolbar space-y-2"><h2 className="font-semibold">Validate before applying settings</h2><p className="text-sm max-w-3xl">The CLI can draft two bounded synthetic repetitions with explicit rate, duration, concurrency and storage caps. The draft is not executable until the target, runner, acceptance limits and accounting verifier are bound. No calibration or configuration change starts from this page.</p></section>
    </>}
    <section className="space-y-3 border-t border-hairline pt-4" aria-labelledby="measured-capacity-title">
      <h2 id="measured-capacity-title" className="font-semibold">Review measured operating points</h2>
      <p className="text-sm max-w-3xl">Import the original measurement JSON from the bounded CLI workflow. This browser checks its structure and acceptance rules, but cannot verify the raw files on your machine. Run the CLI evidence verification before relying on the result. Nothing is uploaded.</p>
      <label className="text-sm">Measurement evidence<input className="block mt-1" type="file" accept="application/json,.json" aria-label="Import calibration measurement" onChange={e=>{void importEvidence(e.target.files?.[0],'measurement');e.target.value='';}} /></label>
      {measured && <div className="space-y-2">
        <p className="text-sm">{measured.state==='PAIRED_MEASUREMENT'?'Paired operating point reported':'No paired operating point passes'}. Source: operator-supplied; raw files not verified by this page.</p>
        <p className="text-sm">Highest paired rate: <strong>{measured.highestPairedRate ?? 'none'}</strong> requests/s. Tested rate with {Math.round(measured.headroomFraction*100)}% headroom: <strong>{measured.recommendedTestedRate ?? 'not yet tested'}</strong>.</p>
        {measured.nextRateToValidate!==null && <p className="text-sm">Next proposed rate to validate: {measured.nextRateToValidate} requests/s. This lower rate has not been measured.</p>}
        <ul className="text-sm list-disc pl-5">{measured.levels.map(l=><li key={l.rate}>{l.rate} requests/s: {l.pass?'paired pass':'not accepted'}{l.problems.length>0?` - ${l.problems.join('; ')}`:''}</li>)}</ul>
        <p className="text-xs text-ink-soft">Applies only to the recorded image, settings, hardware and simulated workload. Not a maximum RPS, production, fleet or endurance certificate.</p>
        <Button variant="outline" onClick={()=>download('capacity-measured-assessment.json',JSON.stringify(measured,null,2))}>Export measured assessment</Button>
      </div>}
    </section>
    <section className="space-y-3 border-t border-hairline pt-4" aria-labelledby="proposal-title">
      <h2 id="proposal-title" className="font-semibold">Review a configuration proposal</h2>
      <p className="text-sm max-w-3xl">Import a changes file with the base settings hash and explicit before/after values. Export supports selected timeout and concurrency properties only. It cannot disable durability or budget protection. Every change requires effective-value readback and paired validation after restart.</p>
      <label className="text-sm">Proposed changes<input className="block mt-1" type="file" accept="application/json,.json" aria-label="Import configuration proposal" onChange={e=>{void importEvidence(e.target.files?.[0],'proposal');e.target.value='';}} /></label>
      {proposal && <div className="space-y-2">
        <p className="text-sm">Draft only - review and validation required.</p>
        <ul className="text-sm list-disc pl-5">{proposal.changes.map(c=><li key={c.key}>{c.key}: {c.before} to {c.after}</li>)}</ul>
        <div className="flex flex-wrap gap-3"><Button variant="outline" onClick={()=>download('capacity-proposal.json',JSON.stringify(proposal,null,2))}>Export proposal and rollback</Button><Button variant="outline" onClick={()=>download('capacity-draft.properties',proposal.properties,'text/plain')}>Export draft properties</Button></div>
      </div>}
    </section>
    <details className="border-t border-hairline pt-4">
      <summary className="font-semibold cursor-pointer">Parameter reference - {catalog.entries.length} reviewed controls</summary>
      <p className="text-sm text-ink-soft my-3">Source defaults are reference values, not recommendations or observed settings. This catalog is not exhaustive. Configuration proposals are drafts and must be checked against effective values before adoption.</p>
      <div className="overflow-x-auto"><table className="text-sm w-full"><thead><tr className="text-left"><th className="p-2">Parameter</th><th className="p-2">Observed</th><th className="p-2">Source default</th><th className="p-2">Considerations</th></tr></thead><tbody>{catalog.entries.map(entry => <tr key={entry.key} className="border-t border-hairline"><td className="p-2 break-all min-w-44">{entry.key}</td><td className="p-2">{String(report?.settings.find(s => s.key === entry.key)?.value ?? 'Unknown')}</td><td className="p-2">{String(entry.source_default)} {entry.unit}</td><td className="p-2 min-w-64 max-w-md">{entry.notes}</td></tr>)}</tbody></table></div>
    </details>
  </div>;
}
