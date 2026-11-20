/** Reviewable application-properties draft. Never applies or certifies changes. */
const limits: Record<string, [number,number]> = {
 'pointsman.intake.max-in-flight':[1,4096],
 'spring.datasource.hikari.maximum-pool-size':[1,256],
 'spring.datasource.hikari.connection-timeout':[250,30000],
 'pointsman.providers.default-timeout-ms':[1,300000],
 'pointsman.providers.connect-timeout-ms':[1,30000],
 'pointsman.fallback.stream-first-chunk-timeout-ms':[1,300000],
 'pointsman.streaming.stream-idle-timeout-ms':[1,300000],
 'pointsman.streaming.sse-timeout-ms':[1,3600000],
};
export function configurationProposal(raw: unknown) {
 if(!raw || typeof raw!=='object' || Array.isArray(raw)) throw new Error('Invalid proposal');
 const o=raw as Record<string,unknown>;
 if(typeof o.baseSettingsHash!=='string' || !/^[a-f0-9]{64}$/.test(o.baseSettingsHash)) throw new Error('Base settings SHA-256 required');
 if(!Array.isArray(o.changes) || !o.changes.length || o.changes.length>8) throw new Error('One to eight changes required');
 const seen=new Set<string>();
 const changes=o.changes.map(x=>{
  if(!x || typeof x!=='object') throw new Error('Invalid change');
  const c=x as Record<string,unknown>, k=c.key;
  if(typeof k!=='string' || !Object.hasOwn(limits,k) || seen.has(k)) throw new Error('Unsupported or duplicate control');
  seen.add(k);const [min,max]=limits[k];
  if(typeof c.before!=='number' || !Number.isSafeInteger(c.before) || c.before<0 || typeof c.after!=='number' || !Number.isSafeInteger(c.after) || c.after<min || c.after>max || c.before===c.after) throw new Error('Invalid property value');
  return {key:k,before:c.before,after:c.after};
 });
 return {kind:'pointsman-configuration-proposal',status:'REQUIRES_REVIEW_AND_PAIRED_VALIDATION',baseSettingsHash:o.baseSettingsHash,changes,
  properties:'# DRAFT ONLY: load through your reviewed Spring configuration mechanism. Restart required.\n'+changes.map(c=>`${c.key}=${c.after}`).join('\n')+'\n',
  rollbackProperties:changes.map(c=>`${c.key}=${c.before}`).join('\n')+'\n',
  instructions:['Confirm the recorded before values and full settings hash against the target deployment.',
   'These export bounds are tool safety caps, not proven application capacity or supported-range certification.',
   'Make a configuration backup; schedule a single-instance maintenance window; drain in-flight work.',
   'Apply only through the deployment configuration source that actually controls these properties; restart.',
   'Read effective values back and run the same paired correctness/latency/recovery validation before adopting.',
   'On regression, drain and restore the prior configuration, restart and verify effective values and accounting.',
   'Do not change journal durability, budget fail-closed behavior, settlement or streaming semantics to improve scores.']};
}
