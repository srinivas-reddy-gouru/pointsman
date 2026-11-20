import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, mkdir, rm, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { canonical, verifyEvidence } from './evidence.mjs';
import { configurationProposal } from '../../dashboard/src/lib/capacity/proposal.ts';
const sha=x=>createHash('sha256').update(x).digest('hex');
async function setup() {
 const root=await mkdtemp(path.join(tmpdir(),'pm-cap-evidence-'));
 const criteria={minDurationSeconds:60,offeredTolerance:0.02,syncP99Ms:1000,streamFirstTokenP99Ms:1000,streamCompletionP99Ms:1000,maxMemoryBytes:10000000,minDiskBytes:500000,maxQueueGrowthPerSecond:0,headroomFraction:0.2};
 const binding={image:'a'.repeat(64),settings:'b'.repeat(64),workload:'c'.repeat(64),hardware:'d'.repeat(64),runner:'e'.repeat(64),criteria:sha(canonical(criteria))};
 const runs=[];
 for(const n of [1,2]){
  const run={id:'run-'+n,repetition:n,rate:1,startedAt:`2026-11-20T00:0${n*2}:00Z`,endedAt:`2026-11-20T00:0${n*2+1}:00Z`,binding,durationSeconds:60,offered:60,completed:50,refused:0,clientErrors:0,generatorMissed:0,syncRequests:25,streamRequests:25,cancellations:10,matchedCancellations:10,providerAttempts:60,providerReceipts:60,unknown:0,violations:0,unexplained:0,chargeDifferenceMicros:0,openReservations:0,journalPending:0,incrementalStreams:true,recoveryPassed:true,overloadBounded:true,recoveryEvidenceHash:sha(String(n)),syncP99Ms:100,streamFirstTokenP99Ms:100,streamCompletionP99Ms:200,peakMemoryBytes:1000000,minimumDiskBytes:1000000,queueGrowthPerSecond:0};
  await mkdir(path.join(root,run.id));const proof='raw evidence '+n;
  await writeFile(path.join(root,run.id,'proof.txt'),proof);
  const manifest=JSON.stringify({run,criteria,files:[{path:'proof.txt',bytes:Buffer.byteLength(proof),sha256:sha(proof)}]});
  await writeFile(path.join(root,run.id,'MANIFEST.json'),manifest);runs.push({...run,evidenceHash:sha(manifest)});
 }
 return {root,m:{schemaVersion:1,kind:'pointsman-capacity-measurement',scope:'isolated-simulated-single-gateway',binding,criteria,runs}};
}
test('verifies both independent manifests and all raw file hashes',async()=>{const {root,m}=await setup();try{assert.equal((await verifyEvidence(m,root)).files,2);}finally{await rm(root,{recursive:true});}});
for(const kind of ['bytes','summary','criteria','symlink','missing'])test(`refuses ${kind} evidence mutation`,async()=>{
 const {root,m}=await setup();try{
  const p=path.join(root,'run-1/proof.txt');
  if(kind==='bytes')await writeFile(p,'changed');
  if(kind==='summary')m.runs[0].unknown=1;
  if(kind==='criteria')m.criteria.syncP99Ms=2000;
  if(kind==='symlink'){await rm(p);await symlink('../run-2/proof.txt',p);}
  if(kind==='missing')await rm(p);
  await assert.rejects(verifyEvidence(m,root));
 }finally{await rm(root,{recursive:true});}
});
test('proposal carries exact rollback and never enables unsafe controls',()=>{
 const p=configurationProposal({baseSettingsHash:'a'.repeat(64),changes:[{key:'pointsman.intake.max-in-flight',before:256,after:128}]});
 assert.match(p.properties,/max-in-flight=128/);assert.match(p.rollbackProperties,/max-in-flight=256/);assert.equal(p.status,'REQUIRES_REVIEW_AND_PAIRED_VALIDATION');
});
for(const key of ['pointsman.usage.journal-enabled','pointsman.budget.failure-mode','__proto__','JDK_JAVA_OPTIONS'])test(`proposal refuses ${key}`,()=>{assert.throws(()=>configurationProposal({baseSettingsHash:'a'.repeat(64),changes:[{key,before:1,after:0}]}));});
test('proposal rejects injection, missing original, duplicate and zero timeout',()=>{
 for(const changes of [[{key:'pointsman.providers.default-timeout-ms',before:60000,after:'1\nmalicious=true'}],[{key:'pointsman.providers.default-timeout-ms',after:2000}],[{key:'pointsman.providers.default-timeout-ms',before:60000,after:0}],Array(2).fill({key:'pointsman.intake.max-in-flight',before:256,after:128})])assert.throws(()=>configurationProposal({baseSettingsHash:'a'.repeat(64),changes}));
});
