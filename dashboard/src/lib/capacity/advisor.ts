/** Pure, deterministic advisory logic shared by the browser and Node CLI.
 * No network, config writes, capacity certification or automatic tuning. */
export const SCHEMA_VERSION = 1;
export const RULES_VERSION = 'capacity-advisor-0.1';
export const MAX_INPUT_BYTES = 1024 * 1024;
export type Severity = 'blocker' | 'measure' | 'notice';
export type Finding = { id: string; severity: Severity; stage: string; title: string; evidence: string; action: string; tradeoff: string };
type Scalar = number | boolean | string | null;
export type Readiness = { observedAt: string; sections: { title: string; values: Record<string, Scalar> }[] };
export type Hardware = {
  scope: 'collector-process' | 'gateway-container';
  platform: string; cpuLimit: number | null; memoryLimitBytes: number | null;
  availableDiskBytes: number | null; observedAt: string;
};
export type Workload = {
  targetRps: number; classes: { name: string; share: number; meanGatewayHoldSeconds: number }[];
  desiredFirstTokenMs: number; desiredSyncCompletionMs: number;
};
export type Fleet = { maxReplicas: number; rolloutSurge: number; processesPerReplica: number;
  poolPerProcess: number; dbMaxConnections: number; otherConnections: number; reserveConnections: number };
export type Input = { schemaVersion: 1; readiness: Readiness; hardware?: Hardware; workload?: Workload; fleet?: Fleet };
export type Assessment = { schemaVersion: 1; rulesVersion: string; assessedAt: string;
  state: 'BLOCKED' | 'INSUFFICIENT_DATA' | 'PROPOSED';
  evidence: 'configuration snapshot and operator assumptions; no workload qualification';
  averageSlots: number | null; maxSafeRps: null; fleetConnections: number | null;
  findings: Finding[]; settings: { key: string; value: Scalar; stage: string }[];
};

// This is an allowlist, NOT a raw environment or arbitrary holder dump.
const FIELDS: Record<string, Record<string, 'number' | 'boolean' | readonly string[]>> = {
  'Tokenizer admission': { mode: ['tokenizer', 'estimate'], activeCapacity: 'number', waitingCapacity: 'number', waitMs: 'number', active: 'number', waiting: 'number' },
  'Streaming limits': { firstEventMs: 'number', idleMs: 'number', totalSseMs: 'number' },
  'Journal and admission': { enabled: 'boolean', intakeMaxInFlight: 'number', maxEntries: 'number', ioConcurrency: 'number', admissionWaitingQ: 'number', active: 'number', queued: 'number', admissionWaitMs: 'number', admissionMaxWaiters: 'number', admissionWaiters: 'number' },
  'Budget stores': { failureMode: ['DENY', 'ALLOW'], redisEnabled: 'boolean', configuredEndpointsDiffer: 'boolean', passing: 'boolean', stale: 'boolean', lastCheckAgeMs: 'number', storeCheckFenceActive: 'boolean' },
  'Cache write guard': { l1MaxWeightBytes: 'number', documents: 'number', maxDocuments: 'number', lastCheckAgeMs: 'number', writesAdmitted: 'boolean', storeChecksPassing: 'boolean' },
  'Telemetry': { tracerPresent: 'boolean', gatewayContentCapture: 'boolean', captureMaxBytesPerSide: 'number' },
};
const MAPPING: [string, string, string][] = [
  ['Journal and admission', 'intakeMaxInFlight', 'pointsman.intake.max-in-flight'],
  ['Journal and admission', 'ioConcurrency', 'pointsman.usage.journal-io-concurrency'],
  ['Journal and admission', 'admissionWaitMs', 'pointsman.usage.journal-admission-wait-ms'],
  ['Journal and admission', 'admissionMaxWaiters', 'pointsman.usage.journal-admission-max-waiters'],
  ['Journal and admission', 'maxEntries', 'pointsman.usage.journal-max-entries'],
  ['Streaming limits', 'firstEventMs', 'pointsman.fallback.stream-first-chunk-timeout-ms'],
  ['Streaming limits', 'idleMs', 'pointsman.streaming.stream-idle-timeout-ms'],
  ['Streaming limits', 'totalSseMs', 'pointsman.streaming.sse-timeout-ms'],
  ['Tokenizer admission', 'activeCapacity', 'pointsman.tokens.max-concurrent-tokenizations'],
  ['Tokenizer admission', 'waitingCapacity', 'pointsman.tokens.max-waiting-tokenizations'],
  ['Tokenizer admission', 'waitMs', 'pointsman.tokens.admission-wait-ms'],
];
function object(v: unknown, name: string): Record<string, unknown> {
  if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error(`${name} must be an object`);
  return v as Record<string, unknown>;
}
function numeric(v: unknown, name: string, min = 0, max = 1e15): number {
  if (typeof v !== 'number' || !Number.isFinite(v) || v < min || v > max) throw new Error(`${name} is outside its numeric range`);
  return v;
}
function timestamp(v: unknown, name: string): string {
  if (typeof v !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z$/.test(v) || !Number.isFinite(Date.parse(v))) throw new Error(`${name} must be a UTC timestamp`);
  if (new Date(v).toISOString().slice(0, 19) !== v.slice(0, 19)) throw new Error(`${name} must be a valid calendar timestamp`);
  return v;
}
function label(v: unknown, name: string): string {
  if (typeof v !== 'string' || !/^[\w .()-]{1,80}$/.test(v)) throw new Error(`${name} must be a short label without secrets or URLs`);
  return v;
}
export function parseReadiness(value: unknown): Readiness {
  const raw = object(value, 'readiness');
  const observedAt = timestamp(raw.observedAt, 'observedAt');
  if (!Array.isArray(raw.sections) || raw.sections.length > 32) throw new Error('readiness.sections must be a bounded array');
  const seen = new Set<string>();
  const sections: Readiness['sections'] = [];
  for (const item of raw.sections) {
    const row = object(item, 'section');
    if (typeof row.title !== 'string' || !Object.hasOwn(FIELDS, row.title)) continue;
    if (seen.has(row.title)) throw new Error('Duplicate readiness section');
    seen.add(row.title);
    const source = object(row.values, 'section values');
    const values: Record<string, Scalar> = {};
    for (const [key, type] of Object.entries(FIELDS[row.title])) {
      const v = source[key];
      // Unknown/sentinel values stay unknown; never coerce a string, boolean or null to zero.
      values[key] = type === 'number' ? (typeof v === 'number' && Number.isFinite(v) && v >= 0 && v <= 1e15 ? v : null)
        : type === 'boolean' ? (typeof v === 'boolean' ? v : null)
        : (typeof v === 'string' && type.includes(v) ? v : null);
    }
    sections.push({ title: row.title, values });
  }
  return { observedAt, sections };
}
export function parseWorkload(value: unknown): Workload {
  const r = object(value, 'workload');
  if (!Array.isArray(r.classes) || r.classes.length < 1 || r.classes.length > 16) throw new Error('Provide 1-16 workload classes');
  const names = new Set<string>();
  const classes = r.classes.map(v => {
    const c = object(v, 'class'); const name = label(c.name, 'class name');
    if (names.has(name)) throw new Error('Workload class names must be unique'); names.add(name);
    return { name, share: numeric(c.share, 'class share', 0, 1), meanGatewayHoldSeconds: numeric(c.meanGatewayHoldSeconds, 'mean gateway hold time', 0.000001, 86400) };
  });
  if (Math.abs(classes.reduce((sum, c) => sum + c.share, 0) - 1) > 1e-6) throw new Error('Workload shares must sum to 1');
  return { targetRps: numeric(r.targetRps, 'target RPS', 0.001, 1e6), classes,
    desiredFirstTokenMs: numeric(r.desiredFirstTokenMs, 'first-token goal', 1, 86400000),
    desiredSyncCompletionMs: numeric(r.desiredSyncCompletionMs, 'sync completion goal', 1, 86400000) };
}
export function parseInput(value: unknown): Input {
  const r = object(value, 'input'); if (r.schemaVersion !== 1) throw new Error('Unsupported capacity schema version');
  const result: Input = { schemaVersion: 1, readiness: parseReadiness(r.readiness) };
  if (r.workload !== undefined) result.workload = parseWorkload(r.workload);
  if (r.hardware !== undefined) {
    const h = object(r.hardware, 'hardware');
    if (h.scope !== 'collector-process' && h.scope !== 'gateway-container') throw new Error('Invalid hardware scope');
    const nullable = (v: unknown, name: string, min = 0) => v === null ? null : numeric(v, name, min);
    result.hardware = { scope: h.scope, platform: label(h.platform, 'platform'), observedAt: timestamp(h.observedAt, 'hardware observation'),
      cpuLimit: nullable(h.cpuLimit, 'CPU limit', 0.000001), memoryLimitBytes: nullable(h.memoryLimitBytes, 'memory limit', 1), availableDiskBytes: nullable(h.availableDiskBytes, 'available disk') };
  }
  if (r.fleet !== undefined) {
    const f = object(r.fleet, 'fleet');
    const get = (key: string, min = 0) => { const n = numeric(f[key], key, min, 1e7); if (!Number.isInteger(n)) throw new Error(`${key} must be an integer`); return n; };
    result.fleet = { maxReplicas: get('maxReplicas', 1), rolloutSurge: get('rolloutSurge'), processesPerReplica: get('processesPerReplica', 1), poolPerProcess: get('poolPerProcess', 1), dbMaxConnections: get('dbMaxConnections', 1), otherConnections: get('otherConnections'), reserveConnections: get('reserveConnections') };
  }
  return result;
}
export function parseJson(text: string): unknown {
  if (new TextEncoder().encode(text).byteLength > MAX_INPUT_BYTES) throw new Error('Input exceeds 1 MiB');
  try { return JSON.parse(text); } catch { throw new Error('Input is not valid JSON'); }
}
export function assess(value: unknown, now = new Date().toISOString()): Assessment {
  const input = parseInput(value); timestamp(now, 'assessment time');
  const findings: Finding[] = [];
  const add = (id: string, severity: Severity, stage: string, title: string, evidence: string, action: string, tradeoff: string) => findings.push({ id, severity, stage, title, evidence, action, tradeoff });
  const values = (title: string) => input.readiness.sections.find(s => s.title === title)?.values ?? {};
  const number = (v: Scalar | undefined) => typeof v === 'number' ? v : null;
  const age = Date.parse(now) - Date.parse(input.readiness.observedAt);
  if (age < -30000 || age > 300000) add('OBSERVATION_AGE', 'blocker', 'evidence', 'Refresh the configuration snapshot', 'Snapshot is over five minutes old or more than 30 seconds in the future.', 'Read the existing operational endpoint again. Historical reports remain historical.', 'Old configuration cannot describe current capacity.');
  if (input.hardware) {
    const ageH = Date.parse(now) - Date.parse(input.hardware.observedAt);
    if (ageH < -30000 || ageH > 300000) add('HARDWARE_AGE', 'measure', 'deployment', 'Refresh the hardware observation', 'Hardware observation is stale or future-dated.', 'Collect in the gateway container at the same time as the configuration.', 'Do not combine unrelated observation windows.');
  }
  if (!input.hardware || input.hardware.scope !== 'gateway-container') add('HARDWARE_SCOPE', 'measure', 'deployment', 'Measure the gateway allocation', 'No gateway-container CPU/memory observation is attached. A collector host may be a different machine.', 'Collect inside the gateway container or supply a reviewed allocation snapshot.', 'Host cores and RAM are not the resources allocated to Pointsman.');
  else if (input.hardware.cpuLimit === null || input.hardware.memoryLimitBytes === null) add('HARDWARE_UNKNOWN', 'measure', 'deployment', 'Complete the resource inventory', 'CPU or memory limit is unknown.', 'Inspect effective container limits, ancestor cgroups and shared services.', 'Unknown does not mean unlimited.');
  const j = values('Journal and admission'); const b = values('Budget stores'); const s = values('Streaming limits');
  if (j.enabled !== true) add('JOURNAL_DURABILITY', 'blocker', 'accounting', 'Verify the durable journal', j.enabled === false ? 'Journal reports disabled.' : 'Journal state is unknown.', 'Keep durable accounting enabled and verify the journal deployment before calibration.', 'No performance score can substitute for accounting correctness.');
  if (b.passing === false || b.stale === true || b.failureMode === 'ALLOW') add('BUDGET_TRUST', 'blocker', 'accounting', 'Resolve budget-store trust first', 'Store checks fail, are stale, or failure mode is ALLOW.', 'Investigate the existing Budget Trust view; preserve DENY behavior.', 'Faster admission without a trustworthy budget is not an acceptable tuning result.');
  else if (b.passing !== true || b.stale !== false || b.failureMode !== 'DENY') add('BUDGET_OBSERVATION', 'measure', 'accounting', 'Read budget-store health', 'A current passing store check with DENY behavior is not present.', 'Use the Budget Trust view and record current health; do not trigger recovery from this advisor.', 'Unknown cached health is not evidence of a healthy store.');
  if (b.configuredEndpointsDiffer === true) add('STORAGE_TOPOLOGY', 'notice', 'deployment', 'Confirm physical storage independence', 'Cache and counter endpoint configurations differ.', 'Document whether services share a disk, host or failure domain.', 'Different addresses do not prove independent storage.');
  const intake = number(j.intakeMaxInFlight);
  let averageSlots: number | null = null;
  if (input.workload) {
    const w = input.workload;
    averageSlots = w.targetRps * w.classes.reduce((sum, c) => sum + c.share * c.meanGatewayHoldSeconds, 0);
    if (intake !== null && averageSlots >= intake) add('INTAKE_MEAN', 'blocker', 'intake', 'Target mean demand reaches the intake ceiling', `Assumed mean occupancy is ${averageSlots.toFixed(2)} slots; observed ceiling is ${intake}.`, 'Measure server-side holding time and test a lower rate or a bounded intake experiment after downstream budgets are checked.', 'Raising intake retains more request state and enlarges each cached streaming-client pool.');
    else add('INTAKE_HEADROOM', 'measure', 'intake', 'Measure bursts and tail occupancy', `Assumed mean occupancy is ${averageSlots.toFixed(2)} slots${intake === null ? '; intake ceiling is unknown' : ` against a ceiling of ${intake}`}.`, 'Validate burst, token-size and provider-duration distributions at the intended rate.', 'The mean-occupancy formula describes a stable average, not safe throughput or p99 behavior.');
    const first = number(s.firstEventMs);
    if (first !== null && first > w.desiredFirstTokenMs) add('FIRST_TOKEN_BUDGET', 'measure', 'streaming', 'First-token goal is tighter than the attempt timeout', `Attempt timer ${first} ms; requested client goal ${w.desiredFirstTokenMs} ms.`, 'Measure preparation and provider first-token intervals before proposing a timeout change.', 'Reducing the timer can reject valid generations; this timer is not the whole request deadline.');
    const wait = number(j.admissionWaitMs);
    if (wait !== null && wait >= Math.min(w.desiredFirstTokenMs, w.desiredSyncCompletionMs)) add('ADMISSION_WAIT_BUDGET', 'measure', 'journal', 'Admission waiting can consume the latency goal', `Journal wait permits ${wait} ms before downstream phases.`, 'Measure actual waiting and define the desired refusal posture. Compare a bounded wait change in an isolated test.', 'Shorter waits trade latency for refusals; they do not make disk writes faster.');
  } else add('WORKLOAD_REQUIRED', 'measure', 'workload', 'Describe the workload', 'No target rate or server-side holding-time assumptions were supplied.', 'Add synchronous and streaming proportions, token sizes and latency goals.', 'Hardware alone cannot determine a safe request rate.');
  if ((number(j.queued) ?? 0) > 0 || (number(j.admissionWaiters) ?? 0) > 0) add('JOURNAL_QUEUE_SAMPLE', 'measure', 'journal', 'Observe journal waiting over time', `This snapshot has ${number(j.queued) ?? 'unknown'} I/O waiters and ${number(j.admissionWaiters) ?? 'unknown'} admission waiters.`, 'Compare queue age/growth with commit and flush latency over a window.', 'A nonzero instantaneous queue does not establish a storage stall.');
  if (s.idleMs === 0) add('STREAM_IDLE_DISABLED', 'measure', 'streaming', 'Review the disabled stream-idle limit', 'Idle timeout is zero.', 'Measure legitimate token gaps and choose a bounded idle policy.', 'Total SSE lifetime is a separate bound; idle changes must not truncate valid streams.');
  let fleetConnections: number | null = null;
  if (input.fleet) {
    const f = input.fleet; fleetConnections = (f.maxReplicas + f.rolloutSurge) * f.processesPerReplica * f.poolPerProcess + f.otherConnections + f.reserveConnections;
    add('DB_FLEET_BUDGET', fleetConnections > f.dbMaxConnections ? 'blocker' : 'notice', 'database', fleetConnections > f.dbMaxConnections ? 'Fleet exceeds the database connection budget' : 'Connection-count budget fits the supplied assumptions', `Budgeted ${fleetConnections} connections including rollout and reserve; server maximum ${f.dbMaxConnections}.`, 'Confirm pool size, database reserved slots and all other clients; measure acquisition and commit waits.', 'A connection-count fit does not prove the database can sustain the transaction rate.');
  } else add('DB_FLEET_REQUIRED', 'measure', 'database', 'Budget database connections across the fleet', 'Maximum replicas, rollout overlap and pool sizes are not supplied.', 'Include other database consumers and operational reserve.', 'Do not set the database pool equal to the gateway in-flight limit.');
  add('CAPACITY_UNMEASURED', 'measure', 'validation', 'Capacity has not been measured by this report', 'This tool reads configuration and assumptions; it has not generated traffic or verified accounting receipts.', 'Freeze a bounded test plan, run two independent repetitions, and reconcile accounting and streaming.', 'A hardware inspection or repeated analysis is not a capacity qualification.');
  findings.sort((a, b) => ['blocker', 'measure', 'notice'].indexOf(a.severity) - ['blocker', 'measure', 'notice'].indexOf(b.severity) || a.id.localeCompare(b.id));
  const settings = MAPPING.map(([section, field, key]) => ({ key, value: values(section)[field] ?? null, stage: section }));
  return { schemaVersion: 1, rulesVersion: RULES_VERSION, assessedAt: now,
    state: findings.some(f => f.severity === 'blocker') ? 'BLOCKED'
      : !input.workload || !input.hardware || !input.fleet || intake === null
        || findings.some(f => ['HARDWARE_SCOPE', 'HARDWARE_UNKNOWN', 'HARDWARE_AGE', 'BUDGET_OBSERVATION'].includes(f.id))
        ? 'INSUFFICIENT_DATA' : 'PROPOSED',
    evidence: 'configuration snapshot and operator assumptions; no workload qualification', averageSlots, maxSafeRps: null, fleetConnections, findings, settings };
}

export type PlanLimits = { durationSeconds: number; maxRps: number; maxOutstanding: number; maxRetainedBytes: number; maxSpend: number };
export function makePlan(value: unknown, rawLimits: unknown, now = new Date().toISOString()) {
  const input = parseInput(value); const report = assess(input, now);
  if (!input.workload) throw new Error('A workload is required for planning');
  const l = object(rawLimits, 'limits');
  const limits: PlanLimits = { durationSeconds: numeric(l.durationSeconds, 'duration', 60, 3600), maxRps: numeric(l.maxRps, 'max RPS', 0.001, 1e6),
    maxOutstanding: numeric(l.maxOutstanding, 'max outstanding', 1, 100000), maxRetainedBytes: numeric(l.maxRetainedBytes, 'retained bytes', 1, 1e13), maxSpend: 0 };
  if (![limits.durationSeconds, limits.maxOutstanding, limits.maxRetainedBytes].every(Number.isInteger)) throw new Error('Duration, outstanding count and storage bytes must be integers');
  if (l.maxSpend !== 0) throw new Error('This planner supports synthetic zero-spend plans only');
  if (input.workload.targetRps > limits.maxRps) throw new Error('Workload exceeds the plan rate cap');
  return { schemaVersion: 1, rulesVersion: RULES_VERSION, kind: 'capacity-validation-draft', executable: false,
    status: report.state === 'BLOCKED' ? 'BLOCKED' : 'REQUIRES_RUNNER_BINDING', limits: { ...limits },
    workload: input.workload, expectedRequestsPerRepetition: Math.floor(input.workload.targetRps * limits.durationSeconds),
    repetitions: 2, maxSafeRps: null, issues: report.findings,
    requiredBindings: ['target and gateway artifact hashes', 'effective configuration and workload hashes', 'isolated synthetic providers and generator', 'accounting oracle and provider receipt verifier', 'predeclared cohort SLOs and resource floors', 'owned stop/drain procedure and evidence budget'],
    acceptance: ['two independent traffic runs; not two analyses of one run', 'scheduled offered-rate fidelity and successful goodput', 'zero UNKNOWN and complete provider receipts for synthetic providers', 'zero accounting violations/unexplained; terminal reservations and drained journal', 'incremental streaming, cancellation and recovery checks', 'resource and latency limits fixed before traffic'],
  };
}
