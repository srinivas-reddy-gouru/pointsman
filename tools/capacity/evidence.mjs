import { readFile, lstat, realpath } from 'node:fs/promises';
import { createReadStream } from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { parseMeasurement } from '../../dashboard/src/lib/capacity/measurement.ts';
export const canonical = value => JSON.stringify(value && typeof value==='object' ? Array.isArray(value) ? value.map(v=>JSON.parse(canonical(v))) : Object.fromEntries(Object.keys(value).sort().map(k=>[k,JSON.parse(canonical(value[k]))])) : value);
const digest = text => createHash('sha256').update(text).digest('hex');
async function hashFile(file) {const hash=createHash('sha256');for await(const block of createReadStream(file))hash.update(block);return hash.digest('hex');}
export async function verifyEvidence(raw, directory) {
 const m=parseMeasurement(raw), root=await realpath(directory);
 if(digest(canonical(m.criteria))!==m.binding.criteria)throw new Error('Criteria content does not match the frozen hash');
 let count=0;
 for(const run of m.runs){
  const dir=path.join(root,run.id);if(await realpath(dir)!==dir)throw new Error('Evidence directory link refused');
  const manifestPath=path.join(dir,'MANIFEST.json'),stat=await lstat(manifestPath);
  if(!stat.isFile() || stat.size>1048576)throw new Error('Invalid evidence manifest');
  const text=await readFile(manifestPath,'utf8');if(digest(text)!==run.evidenceHash)throw new Error('Evidence manifest hash mismatch');
  const manifest=JSON.parse(text),expected={...run};delete expected.evidenceHash;
  if(canonical(manifest.run)!==canonical(expected) || canonical(manifest.criteria)!==canonical(m.criteria))throw new Error('Run summary is not bound by the evidence manifest');
  if(!Array.isArray(manifest.files) || !manifest.files.length || manifest.files.length>5000)throw new Error('Invalid evidence file inventory');
  const seen=new Set();
  for(const item of manifest.files){
   if(typeof item.path!=='string' || !/^[a-zA-Z0-9_.\/-]+$/.test(item.path) || path.isAbsolute(item.path) || item.path.split('/').some(s=>s==='..'||s==='.'||s==='') || item.path==='MANIFEST.json' || seen.has(item.path))throw new Error('Unsafe or duplicate evidence path');
   seen.add(item.path);const file=path.join(dir,item.path);
   if(await realpath(file)!==file)throw new Error('Evidence symlink refused');
   const st=await lstat(file);
   if(!st.isFile() || !Number.isSafeInteger(item.bytes) || st.size!==item.bytes || typeof item.sha256!=='string' || !/^[a-f0-9]{64}$/.test(item.sha256) || await hashFile(file)!==item.sha256)throw new Error('Evidence file changed');
   count++;
  }
 }
 return {pass:true,runs:m.runs.length,files:count,scope:'bytes and summary bindings verified; not independent attestation of collector/oracle truth'};
}
