import {api} from './api';
import {parse,stringify} from 'yaml';
import {jevYaml,type JevDraft,ADVANCED_JEV_LIMITS} from './jevSetup';
export interface JevBaseline { revision:string;state:string;source:string;credentialPresent:boolean;settings:Record<string,unknown> }
export interface JevReview {baselineRevision:string;changes:Record<string,unknown>;instructions:string}
export const jevConfiguration={
 baseline:()=>api<JevBaseline>('/admin/control/jev-configuration'),
 review:(base:JevBaseline,draft:JevDraft)=>api<JevReview>('/admin/control/jev-configuration/review',{method:'POST',body:{expectedRevision:base.revision,settings:settingsOfDraft(draft),consent:draft.consent}}),
};
export function settingsOfDraft(draft:JevDraft):Record<string,unknown>{const s=parse(jevYaml(draft, Object.values(draft.rankings).flatMap(v=>v.split(',').map(x=>x.trim()).filter(Boolean)))).pointsman.jev;delete s['api-key'];return s;}
export function draftFromBaseline(base:JevBaseline):JevDraft {
 const s=base.settings;return {enabled:s.enabled===true,model:String(s.model),endpoint:String(s.endpoint),tenants:(s['allowed-tenants'] as string[]).join(', '),timeout:String(s['timeout-ms']),confidence:String(s['minimum-confidence']),consent:false,rankings:Object.fromEntries(Object.entries(s['task-models'] as Record<string,string[]>).map(([k,v])=>[k,v.join(',')])),limits:Object.fromEntries(ADVANCED_JEV_LIMITS.map(k=>[k,String(s[k])])),probabilityTolerance:Number(s['probability-tolerance'])};
}
export function reviewedJevYaml(review:JevReview):string {
 return '# LOCAL PARTIAL DEPLOYMENT DRAFT  -  NOT APPLIED\n# Baseline: '+review.baselineRevision+'\n# '+review.instructions+'\n'+stringify({pointsman:{jev:review.changes}});
}

export async function verifyJevReferences(draft:JevDraft):Promise<string[]> {
 const tenants=[...new Set(draft.tenants.split(/[\s,]+/).filter(Boolean))];
 if(tenants.length>1000)throw new Error("At most 1000 explicit tenants per draft.");
 const found=await api<string[]>("/admin/lookup/organization-ids",{method:"POST",body:tenants});
 if(tenants.some(id=>!found.includes(id)))throw new Error("Unknown or unavailable tenant identifier. Use exact organization UUIDs.");
 const {models}=await import('./registry');return models.availableIds([...new Set(Object.values(draft.rankings).flatMap(v=>v.split(',').map(x=>x.trim()).filter(Boolean)))]);
}
