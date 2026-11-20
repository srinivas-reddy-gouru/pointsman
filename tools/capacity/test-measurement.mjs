import test from 'node:test';
import assert from 'node:assert/strict';
import { assessMeasurement, parseMeasurement } from '../../dashboard/src/lib/capacity/measurement.ts';
export function fixture() {
 const binding=Object.fromEntries(['image','settings','workload','hardware','runner','criteria'].map((k,i)=>[k,String(i+1).repeat(64)]));
 const run=(id,repetition,rate,start,hash)=>({id,repetition,rate,startedAt:`2026-11-20T00:${start}:00Z`,endedAt:`2026-11-20T00:${String(+start+2).padStart(2,'0')}:00Z`,evidenceHash:hash.repeat(64),binding,
 durationSeconds:120,offered:rate*120,completed:rate*120-10,refused:0,clientErrors:0,generatorMissed:0,syncRequests:rate*60-10,streamRequests:rate*60,cancellations:10,matchedCancellations:10,
 providerAttempts:rate*120,providerReceipts:rate*120,unknown:0,violations:0,unexplained:0,chargeDifferenceMicros:0,openReservations:0,journalPending:0,incrementalStreams:true,recoveryPassed:true,overloadBounded:true,recoveryEvidenceHash:'f'.repeat(64),
 syncP99Ms:500,streamFirstTokenP99Ms:200,streamCompletionP99Ms:1200,peakMemoryBytes:1000000,minimumDiskBytes:100000000,queueGrowthPerSecond:0});
 return {schemaVersion:1,kind:'pointsman-capacity-measurement',scope:'isolated-simulated-single-gateway',binding,criteria:{minDurationSeconds:120,offeredTolerance:0.02,syncP99Ms:1000,streamFirstTokenP99Ms:500,streamCompletionP99Ms:2000,maxMemoryBytes:2000000,minDiskBytes:50000000,maxQueueGrowthPerSecond:0,headroomFraction:0.2},runs:[run('a',1,40,'00','a'),run('b',2,40,'03','b'),run('c',1,50,'06','c'),run('d',2,50,'09','d')]};
}
test('selects only paired tested rate with declared headroom; never maximum RPS',()=>{const r=assessMeasurement(fixture());assert.equal(r.highestPairedRate,50);assert.equal(r.recommendedTestedRate,40);assert.equal(r.maxSafeRps,null);});
test('one paired point yields proposed lower rate, not invented tested rate',()=>{const f=fixture();f.runs=f.runs.slice(2);const r=assessMeasurement(f);assert.equal(r.recommendedTestedRate,null);assert.equal(r.nextRateToValidate,40);});
for (const [key,value] of Object.entries({refused:1,clientErrors:1,generatorMissed:1,matchedCancellations:9,providerReceipts:1,unknown:1,violations:1,unexplained:1,chargeDifferenceMicros:1,openReservations:1,journalPending:1,incrementalStreams:false,recoveryPassed:false,overloadBounded:false,syncP99Ms:1001,streamFirstTokenP99Ms:501,streamCompletionP99Ms:2001,peakMemoryBytes:2000001,minimumDiskBytes:1,queueGrowthPerSecond:1,durationSeconds:60,syncRequests:0,streamRequests:0,offered:1,completed:1})) {
 test(`reject recommendation on ${key}`,()=>{const f=fixture();f.runs[0][key]=value;const r=assessMeasurement(f);assert.equal(r.recommendedTestedRate,null);assert.equal(r.highestPairedRate,null);assert.ok(r.levels[0].problems.length);});
}
test('bad lower point prevents jumping to later passing rate',()=>{const f=fixture();f.runs[0].unknown=1;assert.equal(assessMeasurement(f).highestPairedRate,null);});
test('missing repetition cannot qualify',()=>{const f=fixture();f.runs.splice(0,1);assert.equal(assessMeasurement(f).state,'NO_PAIRED_PASS');});
test('different binding cannot qualify',()=>{const f=fixture();f.runs[0].binding={...f.binding,image:'f'.repeat(64)};assert.equal(assessMeasurement(f).state,'NO_PAIRED_PASS');});
test('duplicate evidence cannot count twice',()=>{const f=fixture();f.runs[1].evidenceHash=f.runs[0].evidenceHash;assert.throws(()=>parseMeasurement(f),/Duplicate/);});
test('overlapping executions cannot count independently',()=>{const f=fixture();f.runs[1].startedAt=f.runs[0].startedAt;assert.throws(()=>parseMeasurement(f),/overlapping/);});
test('missing fields, numeric strings, nulls and NaN rejected',()=>{for(const value of [undefined,null,'0',NaN]){const f=fixture();f.runs[0].unknown=value;assert.throws(()=>parseMeasurement(f));}});
test('unknown fields and secrets stripped from export',()=>{const f=fixture();f.secret='canary';f.runs[0].token='canary';assert.ok(!JSON.stringify(parseMeasurement(f)).includes('canary'));});
test('future malformed dates and arbitrary scope rejected',()=>{const f=fixture();f.runs[0].startedAt='2026-02-30T00:00:00Z';assert.throws(()=>parseMeasurement(f));f.runs[0].startedAt='2026-11-20T00:00:00Z';f.scope='production';assert.throws(()=>parseMeasurement(f));});
test('zero-sized resources and unbounded thresholds refused',()=>{for(const [k,v] of [['maxMemoryBytes',0],['offeredTolerance',1],['headroomFraction',0],['minDurationSeconds',1]]){const f=fixture();f.criteria[k]=v;assert.throws(()=>parseMeasurement(f));}});
