/** Offline interpretation of operator-supplied, hash-verified calibration evidence.
 * Hashes bind files, not the truth of a measurement. Never an endurance certificate. */
export const MEASUREMENT_VERSION = 1;
const HASH = /^[a-f0-9]{64}$/;
const ID = /^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,95}$/;
type Binding = { image: string; settings: string; workload: string; hardware: string; runner: string; criteria: string };
export type Criteria = { minDurationSeconds: number; offeredTolerance: number; syncP99Ms: number;
  streamFirstTokenP99Ms: number; streamCompletionP99Ms: number; maxMemoryBytes: number;
  minDiskBytes: number; maxQueueGrowthPerSecond: number; headroomFraction: number };
export type MeasurementRun = { id: string; repetition: number; rate: number; startedAt: string; endedAt: string;
  evidenceHash: string; binding: Binding; durationSeconds: number; offered: number; completed: number;
  refused: number; clientErrors: number; generatorMissed: number; syncRequests: number; streamRequests: number;
  cancellations: number; matchedCancellations: number; providerAttempts: number; providerReceipts: number;
  unknown: number; violations: number; unexplained: number; chargeDifferenceMicros: number;
  openReservations: number; journalPending: number; incrementalStreams: boolean;
  recoveryPassed: boolean; overloadBounded: boolean; recoveryEvidenceHash: string;
  syncP99Ms: number; streamFirstTokenP99Ms: number; streamCompletionP99Ms: number;
  peakMemoryBytes: number; minimumDiskBytes: number; queueGrowthPerSecond: number };
export type Measurement = { schemaVersion: 1; kind: 'pointsman-capacity-measurement';
  scope: 'isolated-simulated-single-gateway'; binding: Binding; criteria: Criteria; runs: MeasurementRun[] };
export type MeasurementAssessment = { kind: 'pointsman-capacity-assessment'; source: 'operator-supplied evidence';
  state: 'PAIRED_MEASUREMENT' | 'NO_PAIRED_PASS'; binding: Binding;
  levels: { rate: number; pass: boolean; problems: string[]; runIds: string[] }[];
  highestPairedRate: number | null; recommendedTestedRate: number | null; nextRateToValidate: number | null;
  maxSafeRps: null; headroomFraction: number; scope: string; limitations: string[] };
function obj(x: unknown): Record<string, unknown> {
  if (!x || typeof x !== 'object' || Array.isArray(x)) throw new Error('Expected an object');
  return x as Record<string, unknown>;
}
function number(x: unknown, min = 0, max = Number.MAX_SAFE_INTEGER, integer = false): number {
  if (typeof x !== 'number' || !Number.isFinite(x) || x < min || x > max || (integer && !Number.isSafeInteger(x))) throw new Error('Invalid numeric measurement');
  return x;
}
function hash(x: unknown): string { if (typeof x !== 'string' || !HASH.test(x)) throw new Error('Expected SHA-256'); return x; }
function flag(x: unknown): boolean { if (typeof x !== 'boolean') throw new Error('Expected explicit boolean'); return x; }
function time(x: unknown): string {
  if (typeof x !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,3})?Z$/.test(x) || !Number.isFinite(Date.parse(x)) || new Date(x).toISOString().slice(0,19) !== x.slice(0,19)) throw new Error('Expected valid UTC timestamp');
  return x;
}
function binding(x: unknown): Binding {
  const o = obj(x); return { image: hash(o.image), settings: hash(o.settings), workload: hash(o.workload), hardware: hash(o.hardware), runner: hash(o.runner), criteria: hash(o.criteria) };
}
export function parseMeasurement(raw: unknown): Measurement {
  const o = obj(raw);
  if (o.schemaVersion !== 1 || o.kind !== 'pointsman-capacity-measurement' || o.scope !== 'isolated-simulated-single-gateway') throw new Error('Unsupported measurement scope');
  const c = obj(o.criteria);
  const criteria: Criteria = { minDurationSeconds: number(c.minDurationSeconds,60,3600), offeredTolerance: number(c.offeredTolerance,0,0.05),
    syncP99Ms: number(c.syncP99Ms,1,300000), streamFirstTokenP99Ms: number(c.streamFirstTokenP99Ms,1,300000),
    streamCompletionP99Ms: number(c.streamCompletionP99Ms,1,300000), maxMemoryBytes: number(c.maxMemoryBytes,1),
    minDiskBytes: number(c.minDiskBytes,1), maxQueueGrowthPerSecond: number(c.maxQueueGrowthPerSecond,0,0.01), headroomFraction: number(c.headroomFraction,0.1,0.5) };
  if (!Array.isArray(o.runs) || o.runs.length < 2 || o.runs.length > 40) throw new Error('Require two to forty runs');
  const runs = o.runs.map(rawRun => {
    const r = obj(rawRun); if (typeof r.id !== 'string' || !ID.test(r.id)) throw new Error('Invalid run ID');
    const n = (k: string) => number(r[k],0,Number.MAX_SAFE_INTEGER,true);
    return { id: r.id, repetition: number(r.repetition,1,2,true), rate: number(r.rate,0.001,1000000), startedAt: time(r.startedAt), endedAt: time(r.endedAt),
      evidenceHash: hash(r.evidenceHash), binding: binding(r.binding), durationSeconds: number(r.durationSeconds,1,3600),
      offered:n('offered'), completed:n('completed'), refused:n('refused'), clientErrors:n('clientErrors'), generatorMissed:n('generatorMissed'),
      syncRequests:n('syncRequests'), streamRequests:n('streamRequests'), cancellations:n('cancellations'), matchedCancellations:n('matchedCancellations'),
      providerAttempts:n('providerAttempts'), providerReceipts:n('providerReceipts'), unknown:n('unknown'), violations:n('violations'), unexplained:n('unexplained'),
      chargeDifferenceMicros:number(r.chargeDifferenceMicros,-Number.MAX_SAFE_INTEGER,Number.MAX_SAFE_INTEGER,true),
      openReservations:n('openReservations'), journalPending:n('journalPending'), incrementalStreams:flag(r.incrementalStreams),
      recoveryPassed:flag(r.recoveryPassed), overloadBounded:flag(r.overloadBounded), recoveryEvidenceHash:hash(r.recoveryEvidenceHash),
      syncP99Ms:number(r.syncP99Ms), streamFirstTokenP99Ms:number(r.streamFirstTokenP99Ms), streamCompletionP99Ms:number(r.streamCompletionP99Ms),
      peakMemoryBytes:number(r.peakMemoryBytes,1), minimumDiskBytes:number(r.minimumDiskBytes), queueGrowthPerSecond:number(r.queueGrowthPerSecond,-1000000,1000000) };
  });
  if (new Set(runs.map(r => r.id)).size !== runs.length || new Set(runs.map(r => r.evidenceHash)).size !== runs.length) throw new Error('Duplicate run or evidence is not a repetition');
  const chronological = [...runs].sort((a,b) => Date.parse(a.startedAt)-Date.parse(b.startedAt));
  for (let i=0;i<chronological.length;i++) {
    const r=chronological[i]; const seconds=(Date.parse(r.endedAt)-Date.parse(r.startedAt))/1000;
    if (seconds < r.durationSeconds || seconds > 7200 || (i && Date.parse(r.startedAt) < Date.parse(chronological[i-1].endedAt))) throw new Error('Invalid or overlapping run intervals');
  }
  return { schemaVersion:1, kind:'pointsman-capacity-measurement', scope:'isolated-simulated-single-gateway', binding:binding(o.binding), criteria, runs };
}
export function assessMeasurement(raw: unknown): MeasurementAssessment {
  const m=parseMeasurement(raw), c=m.criteria;
  const levels=[...new Set(m.runs.map(r=>r.rate))].sort((a,b)=>a-b).map(rate=>{
    const runs=m.runs.filter(r=>r.rate===rate), problems:string[]=[];
    if (runs.length!==2 || new Set(runs.map(r=>r.repetition)).size!==2) problems.push('Two independent repetitions are required');
    for (const r of runs) {
      const fail=(test:boolean,why:string)=>{if(!test) problems.push(`${r.id}: ${why}`);};
      fail(JSON.stringify(r.binding)===JSON.stringify(m.binding),'artifact/configuration/workload/hardware/criteria binding mismatch');
      fail(r.durationSeconds>=c.minDurationSeconds,'measurement too short');
      fail(r.offered>0 && Math.abs(r.offered/(rate*r.durationSeconds)-1)<=c.offeredTolerance,'offered-rate fidelity');
      fail(r.generatorMissed===0,'generator missed scheduled requests');
      fail(r.completed+r.refused+r.clientErrors+r.cancellations===r.offered,'client population does not reconcile');
      fail(r.refused===0 && r.clientErrors===0,'normal workload errors/refusals');
      fail(r.syncRequests>0 && r.streamRequests>0 && r.syncRequests+r.streamRequests+r.cancellations===r.offered,'sync/stream cohort coverage');
      fail(r.cancellations>0 && r.cancellations===r.matchedCancellations,'cancellation accounting');
      fail(r.providerAttempts>0 && r.providerAttempts===r.providerReceipts && r.unknown===0,'provider receipts/UNKNOWN');
      fail(r.violations===0 && r.unexplained===0 && r.chargeDifferenceMicros===0 && r.openReservations===0 && r.journalPending===0,'durable accounting');
      fail(r.incrementalStreams,'incremental streaming proof');
      fail(r.overloadBounded && r.recoveryPassed,'bounded overload and recovery');
      fail(r.syncP99Ms<=c.syncP99Ms && r.streamFirstTokenP99Ms<=c.streamFirstTokenP99Ms && r.streamCompletionP99Ms<=c.streamCompletionP99Ms,'cohort latency limits');
      fail(r.peakMemoryBytes<=c.maxMemoryBytes && r.minimumDiskBytes>=c.minDiskBytes && r.queueGrowthPerSecond<=c.maxQueueGrowthPerSecond,'resource or queue-growth limits');
    }
    return {rate,pass:problems.length===0,problems,runIds:runs.map(r=>r.id)};
  });
  // Do not select a higher passing rate over a lower failed/undersampled point.
  const stable: number[]=[];
  for (const level of levels) { if(!level.pass) break; stable.push(level.rate); }
  const highest=stable.length ? stable[stable.length-1] : null;
  const ceiling=highest===null ? null : highest*(1-c.headroomFraction);
  const supported=ceiling===null ? [] : stable.filter(r=>r<=ceiling);
  return {kind:'pointsman-capacity-assessment',source:'operator-supplied evidence',state:highest===null?'NO_PAIRED_PASS':'PAIRED_MEASUREMENT',binding:m.binding,
    levels,highestPairedRate:highest,recommendedTestedRate:supported.length?supported[supported.length-1]:null,
    nextRateToValidate:highest!==null && !supported.length ? Math.floor(highest*(1-c.headroomFraction)*1000)/1000 : null,
    maxSafeRps:null,headroomFraction:c.headroomFraction,scope:m.scope,
    limitations:['Applies only to the bound artifact, configuration, hardware allocation and simulated workload.',
      'Imported summaries and hashes are not independent attestation of the source measurements.',
      'The CLI verifies evidence files; review the collector and accounting oracle before trusting a recommendation.',
      'A short paired operating point is not a maximum capacity, endurance, fleet or real-provider guarantee.',
      'A lower untested headroom rate is a proposal to validate, not a measured pass.']};
}
