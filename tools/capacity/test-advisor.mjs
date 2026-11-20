import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { assess, parseInput, parseReadiness, parseJson, makePlan } from '../../dashboard/src/lib/capacity/advisor.ts';
import { fixtureInput } from '../../dashboard/src/lib/capacity/fixtures.ts';
import { renderReport } from '../../dashboard/src/lib/capacity/html.ts';
import { cpuSetCount, quotaCount, cgroupDirectory, inspectHost } from './host.mjs';
const now = '2026-11-19T15:00:00Z';
const limits = { durationSeconds: 600, maxRps: 50, maxOutstanding: 384, maxRetainedBytes: 1e9, maxSpend: 0 };
const ids = report => report.findings.map(x => x.id);
test('mean mixed demand is 120 slots; it is not a maximum-rate certification', () => {
  const r = assess(fixtureInput(), now); assert.equal(r.averageSlots, 120); assert.equal(r.maxSafeRps, null); assert.equal(r.fleetConnections, 95); assert.equal(r.state, 'PROPOSED');
  assert.ok(ids(r).includes('CAPACITY_UNMEASURED'));
});
test('all-stream demand reaches 500 slots, blocked against the same 384', () => {
  const x = fixtureInput(); x.workload.classes[0].share = 0; x.workload.classes[1].share = 1;
  const r = assess(x, now); assert.equal(r.averageSlots, 500); assert.equal(r.state, 'BLOCKED'); assert.ok(ids(r).includes('INTAKE_MEAN'));
});
test('rollout overlap counts toward DB limit', () => { const x = fixtureInput(); x.fleet.rolloutSurge = 2; const r = assess(x, now); assert.equal(r.fleetConnections, 115); assert.equal(r.state, 'BLOCKED'); });
test('no workload means no inferred demand or safe rate', () => { const x = fixtureInput(); delete x.workload; const r = assess(x, now); assert.equal(r.averageSlots, null); assert.equal(r.state, 'INSUFFICIENT_DATA'); });
test('snapshot staleness blocks, including a future-dated snapshot', () => {
  for (const time of ['2026-11-19T14:54:59Z', '2026-11-19T15:00:31Z']) { const x = fixtureInput(); x.readiness.observedAt = time; assert.equal(assess(x, now).state, 'BLOCKED'); }
});
test('collector-machine CPU is never represented as gateway allocation', () => { const x = fixtureInput(); x.hardware.scope = 'collector-process'; assert.ok(ids(assess(x, now)).includes('HARDWARE_SCOPE')); });
test('stale hardware prompts measurement', () => { const x = fixtureInput(); x.hardware.observedAt = '2026-11-19T13:00:00Z'; assert.ok(ids(assess(x, now)).includes('HARDWARE_AGE')); });
test('missing or nonnumeric gauges remain unknown rather than zero', () => {
  const x = fixtureInput(); x.readiness.sections[0].values.intakeMaxInFlight = '384';
  const r = assess(x, now); assert.equal(r.settings.find(s => s.key === 'pointsman.intake.max-in-flight').value, null);
});
test('disabled and missing journal block; snapshot alone cannot prove fsync', () => {
  for (const enabled of [false, null, 'true']) { const x = fixtureInput(); x.readiness.sections[0].values.enabled = enabled; assert.ok(ids(assess(x, now)).includes('JOURNAL_DURABILITY')); }
});
test('actual ALLOW budget mode blocks; unknown mode requires evidence', () => {
  const x = fixtureInput(); x.readiness.sections[2].values.failureMode = 'ALLOW'; assert.ok(ids(assess(x, now)).includes('BUDGET_TRUST'));
  x.readiness.sections[2].values.failureMode = 'fictional'; assert.ok(ids(assess(x, now)).includes('BUDGET_OBSERVATION'));
});
test('negative cached-check age is not healthy age zero', () => { const x = fixtureInput(); x.readiness.sections[2].values.lastCheckAgeMs = -1; assert.equal(parseInput(x).readiness.sections[2].values.lastCheckAgeMs, null); });
test('nonzero queue is an observation, not a proved disk stall', () => { const x = fixtureInput(); x.readiness.sections[0].values.queued = 1; const f = assess(x, now).findings.find(f => f.id === 'JOURNAL_QUEUE_SAMPLE'); assert.equal(f.severity, 'measure'); assert.match(f.tradeoff, /does not establish/); });
test('a tight client goal and long journal wait produce distinct findings', () => { const r = assess(fixtureInput(), now); assert.ok(ids(r).includes('ADMISSION_WAIT_BUDGET')); assert.ok(ids(r).includes('FIRST_TOKEN_BUDGET')); });
test('secrets, raw provider text and arbitrary report claims are not exported', () => {
  const x = fixtureInput(); x.apiKey = 'secret-canary'; x.qualification = 'DURATION_QUALIFIED';
  x.readiness.sections[0].values.password = 'secret-canary'; x.readiness.sections.push({ title: 'private', values: { prompt: 'secret-canary' } });
  assert.ok(!JSON.stringify(parseInput(x)).includes('secret-canary')); assert.ok(!JSON.stringify(assess(x, now)).includes('DURATION_QUALIFIED'));
});
test('duplicate known sections refused; unknown prototype names discarded', () => {
  const x = fixtureInput(); x.readiness.sections.push(x.readiness.sections[0]); assert.throws(() => parseInput(x), /Duplicate/);
  const y = fixtureInput(); y.readiness.sections.push({ title: '__proto__', values: { secret: true } }); assert.equal(parseInput(y).readiness.sections.length, 4);
});
for (const [name, mutate] of [
  ['negative rate', x => x.workload.targetRps = -1], ['string rate', x => x.workload.targetRps = '50'],
  ['NaN rate', x => x.workload.targetRps = NaN], ['infinite memory', x => x.hardware.memoryLimitBytes = Infinity],
  ['invalid share sum', x => x.workload.classes[0].share = 0.9], ['duplicate cohort', x => x.workload.classes[1].name = 'Sync'],
  ['HTML cohort', x => x.workload.classes[0].name = '<img onerror=alert(1)>'], ['zero replicas', x => x.fleet.maxReplicas = 0],
  ['fractional replicas', x => x.fleet.maxReplicas = 1.5], ['unsupported schema', x => x.schemaVersion = 2],
]) test(`reject ${name}`, () => { const x = fixtureInput(); mutate(x); assert.throws(() => parseInput(x)); });
test('JSON size cap and invalid JSON refused without echoing input', () => { assert.throws(() => parseJson(' '.repeat(1024 * 1024 + 1)), /exceeds/); assert.throws(() => parseJson('secret-no-json'), e => !e.message.includes('secret-no-json')); });
test('timestamps must include UTC time', () => { assert.throws(() => parseReadiness({ observedAt: 'yesterday', sections: [] })); });
test('normalized nonexistent dates are rejected', () => {
  for (const observedAt of ['2026-02-30T15:00:00Z', '2026-11-19T24:00:00Z'])
    assert.throws(() => parseReadiness({ observedAt, sections: [] }));
});
test('zero allocation is invalid but zero disk space remains an observation', () => {
  for (const key of ['cpuLimit', 'memoryLimitBytes']) { const x = fixtureInput(); x.hardware[key] = 0; assert.throws(() => parseInput(x)); }
  const x = fixtureInput(); x.hardware.availableDiskBytes = 0; assert.equal(parseInput(x).hardware.availableDiskBytes, 0);
});
test('incomplete or stale hardware cannot produce a complete proposal', () => {
  for (const change of [x => x.hardware.scope = 'collector-process', x => x.hardware.cpuLimit = null,
    x => x.hardware.observedAt = '2026-11-19T14:00:00Z', x => delete x.readiness.sections[0].values.intakeMaxInFlight,
    x => delete x.readiness.sections[2].values.passing]) {
    const x = fixtureInput(); change(x); assert.equal(assess(x, now).state, 'INSUFFICIENT_DATA');
  }
});
test('report generation is deterministic; HTML escapes untrusted text', () => {
  assert.deepEqual(assess(fixtureInput(), now), assess(fixtureInput(), now)); const r = assess(fixtureInput(), now); r.findings[0].title = '<script>alert(1)</script>';
  const html = renderReport(r); assert.ok(!html.includes('<script>')); assert.ok(html.includes('&lt;script&gt;')); assert.ok(html.includes("default-src 'none'"));
});
test('plans bind two reps but never claim readiness to execute or qualify', () => { const p = makePlan(fixtureInput(), limits, now); assert.equal(p.repetitions, 2); assert.equal(p.executable, false); assert.equal(p.expectedRequestsPerRepetition, 30000); assert.equal(p.status, 'REQUIRES_RUNNER_BINDING'); });
test('blocked plan remains blocked and drops unknown fields', () => { const x = fixtureInput(); x.readiness.sections[0].values.enabled = false; const p = makePlan(x, { ...limits, secret: 'canary' }, now); assert.equal(p.status, 'BLOCKED'); assert.ok(!JSON.stringify(p).includes('canary')); });
for (const [field, value] of [['maxSpend', 1], ['maxRps', 49], ['durationSeconds', 3601], ['maxOutstanding', 0], ['maxRetainedBytes', 1.5]]) test(`plan rejects unsafe ${field}`, () => { assert.throws(() => makePlan(fixtureInput(), { ...limits, [field]: value }, now)); });
test('cpuset counts ranges without counting overlapping CPUs twice', () => { assert.equal(cpuSetCount('0-3,2-5,8'), 7); assert.equal(cpuSetCount('3-1'), null); assert.equal(cpuSetCount('x'), null); assert.equal(cpuSetCount('0-999999999'), null); });
test('quota respects fractional cores and unlimited markers', () => { assert.equal(quotaCount('150000 100000'), 1.5); assert.equal(quotaCount('max 100000'), null); assert.equal(quotaCount('1000 0'), null); });
test('cgroup mapping rejects traversal and honors a namespaced root', () => {
  const mount = '36 29 0:32 /slice /sys/fs/cgroup rw - cgroup2 cgroup rw';
  assert.deepEqual(cgroupDirectory('0::/slice/container', mount), { dir: '/sys/fs/cgroup/container', mount: '/sys/fs/cgroup' });
  assert.equal(cgroupDirectory('0::/slice/../../outside', mount), null);
});
test('parent limits override child unlimited cgroup limits', async () => {
  const text = { '/proc/self/cgroup': '0::/child', '/proc/self/mountinfo': '36 29 0:32 / /sys/fs/cgroup rw - cgroup2 cgroup rw',
    '/sys/fs/cgroup/child/cpu.max': 'max 100000', '/sys/fs/cgroup/cpu.max': '50000 100000',
    '/sys/fs/cgroup/child/memory.max': 'max', '/sys/fs/cgroup/memory.max': '1073741824' };
  const h = await inspectHost({ gatewayContainer: true, readText: async k => text[k] ?? null, platform: 'linux' });
  assert.equal(h.cpuLimit, 0.5); assert.equal(h.memoryLimitBytes, 1073741824);
});
test('unsupported host allocation is unknown, not host physical RAM', async () => { const h = await inspectHost({ platform: 'darwin' }); assert.equal(h.cpuLimit, null); assert.equal(h.memoryLimitBytes, null); assert.equal(h.scope, 'collector-process'); });
test('CLI creates restrictive files, refuses overwrite and unknown operations', async () => {
  const dir = await mkdtemp(path.join(tmpdir(), 'capacity-cli-test-'));
  try {
    const input = path.join(dir, 'input.json'), out = path.join(dir, 'report.json');
    await writeFile(input, JSON.stringify(fixtureInput(new Date().toISOString())));
    const cli = fileURLToPath(new URL('./cli.mjs', import.meta.url));
    const run = args => spawnSync(process.execPath, [cli, ...args], { encoding: 'utf8' });
    assert.equal(run(['assess', '--input', input, '--out', out]).status, 0);
    const before = await readFile(out, 'utf8'); assert.equal(JSON.parse(before).maxSafeRps, null);
    assert.equal(run(['assess', '--input', input, '--out', out]).status, 2); assert.equal(await readFile(out, 'utf8'), before);
    assert.equal(run(['apply', '--out', out]).status, 2); assert.equal(run(['assess', '--input', input, '--token', 'SECRET', '--out', out]).status, 2);
  } finally { await rm(dir, { recursive: true, force: true }); }
});
