import {it,expect,vi,afterEach} from 'vitest';
import {parse} from 'yaml';
import {draftFromBaseline,settingsOfDraft,reviewedJevYaml,jevConfiguration,type JevBaseline} from '@/lib/jevConfiguration';
import {jevYaml} from '@/lib/jevSetup';
const baseline:JevBaseline={revision:'held-baseline',state:'disabled',source:'configured',credentialPresent:false,settings:{enabled:false,endpoint:'https://example.test/classify',model:'jev-1.13.0','timeout-ms':1337,'connect-timeout-ms':123,'minimum-confidence':0.93,'max-concurrent':7,'requests-per-minute':97,'max-calls-per-process':54321,'breaker-failures':11,'breaker-open-ms':34000,'max-input-characters':15432,'max-messages':61,'max-request-bytes':45678,'max-response-bytes':33445,'probability-tolerance':0.00002,'allowed-tenants':['org-a'],'task-models':{code:['model-a'],chat:['model-b']}}};
afterEach(()=>vi.unstubAllGlobals());
it('hydrates every non-default bound and preserves complete ordered rankings',()=>{
 const d=draftFromBaseline(baseline);expect(settingsOfDraft(d)).toEqual(baseline.settings);
 d.rankings.code=Array.from({length:1000},(_,i)=>`model-${i}`).join(',');const s=settingsOfDraft(d);expect((s['task-models'] as Record<string,string[]>).code).toHaveLength(1000);expect((s['task-models'] as Record<string,string[]>).chat).toEqual(['model-b']);
 for(const [k,v] of Object.entries(baseline.settings))if(k!=='task-models')expect(s[k],k).toEqual(v);
 expect(JSON.stringify(s)).not.toContain('api-key');
});
it('partial export contains only reviewed changes and baseline instructions',()=>{
 const output=reviewedJevYaml({baselineRevision:'held',changes:{'task-models':{code:['last','first']}},instructions:'Replace the complete map; preserve omitted settings.'});
 expect(parse(output).pointsman.jev).toEqual({'task-models':{code:['last','first']}});expect(output).toContain('Baseline: held');expect(output).not.toContain('api-key');
});
it('rejects unsafe bounds and requires consent only for enabled conversation export',()=>{
 const d=draftFromBaseline(baseline);d.enabled=true;expect(()=>settingsOfDraft(d)).toThrow(/Acknowledge/);d.consent=true;d.limits!['connect-timeout-ms']='1338';expect(()=>settingsOfDraft(d)).toThrow(/Timeout/);d.limits!['connect-timeout-ms']='123';d.limits!['max-concurrent']='0';expect(()=>settingsOfDraft(d)).toThrow(/limit/);
});
it('checks the baseline on review without auto retrying conflict or invoking classifiers',async()=>{
 const fetch=vi.fn().mockResolvedValue(new Response(JSON.stringify({error:{message:'Jev baseline changed'}}),{status:409}));vi.stubGlobal('fetch',fetch);
 await expect(jevConfiguration.review(baseline,draftFromBaseline(baseline))).rejects.toThrow('baseline changed');expect(fetch).toHaveBeenCalledTimes(1);
 expect(String(fetch.mock.calls[0][0])).toBe('/admin/control/jev-configuration/review');
});
it('hidden invalid model blocks complete starter export',()=>{const d=draftFromBaseline(baseline);d.enabled=true;d.consent=true;d.rankings.code='model-a,missing-last';expect(()=>jevYaml(d,['model-a','model-b'])).toThrow(/registered/);});
