import {readFileSync,writeFileSync} from 'node:fs';
import { expect, it } from 'vitest';
import { fromModel, draftToRequest } from '@/pages/connect/modelLifecycle';
import { fromProvider, draftToRequest as providerRequest } from '@/pages/connect/ProviderForm';
import {changedRegistryFields,type Model,type Provider} from '@/lib/registry';
it('alias-only model edit preserves populated declarations, zero and unknown', () => {
 const m = { provider_name:'fake', model_id:'reasoner', aliases:[], input_per1k:0, output_per1k:0.1, cache_read_per1k:0, cache_write_per1k:null, context_window:128000, max_output:8000, max_input:120000, context_overflow:'TRUNCATE', capabilities:{input_modalities:['text'],output_modalities:['text'],token_encoding:'o200k_base',reasoning_effort:'high',features:['reasoning'],tier:'premium'}, family:'r1', deprecated_at:'2026-10-01T12:34:56Z', lifecycle:'ACTIVE', enabled:true } as unknown as Model;
 const d=fromModel(m); d.aliases='new-alias'; const req=draftToRequest(d);
 expect(changedRegistryFields(draftToRequest(fromModel(m)),req)).toEqual({aliases:['new-alias']});
 const path='../gateway/src/test/resources/dashboard-model-edit.json';if(process.env.POINTSMAN_WRITE_UI_CONTRACT==='1')writeFileSync(path,JSON.stringify(req,null,2)+'\n');expect(JSON.parse(readFileSync(path,'utf8'))).toEqual(JSON.parse(JSON.stringify(req)));
 for(const key of ['capabilities','max_input','context_overflow','family','deprecated_at','cache_read_per1k','cache_write_per1k'] as const) expect(req[key as keyof typeof req],key).toEqual(m[key as keyof Model]);
});
it('ordinary provider edit preserves custom non-secret headers', () => {
 const p={name:'fake',adapter_type:'openai_compatible',base_url:'http://127.0.0.1:9',credential_ref:'env:PATH',quirks:{},extra_headers:{'X-Organization':'team-a'},enabled:false,timeout_ms:1234} as unknown as Provider;
 const d=fromProvider(p);d.timeout_ms='4321';expect(providerRequest(d).extra_headers).toEqual(p.extra_headers);const path='../gateway/src/test/resources/dashboard-provider-edit.json';const req=providerRequest(d);if(process.env.POINTSMAN_WRITE_UI_CONTRACT==='1')writeFileSync(path,JSON.stringify(req,null,2)+'\n');expect(JSON.parse(readFileSync(path,'utf8'))).toEqual(JSON.parse(JSON.stringify(req)));
});

it('untouched lifecycle instants and tags with separators retain exact stored values',()=>{const m={provider_name:'p',model_id:'m',enabled:true,lifecycle:'DEPRECATED',retirement_date:'2027-01-01T12:34:56.123Z',tags:['alpha beta','comma,tag'],family:' family ',aliases:[],capabilities:null} as unknown as Model;const d=fromModel(m);d.aliases='new';const req=draftToRequest(d);expect(req.retirement_date).toBe(m.retirement_date);expect(req.tags).toEqual(m.tags);expect(req.family).toBe(m.family);expect(changedRegistryFields(draftToRequest(fromModel(m)),req)).toEqual({aliases:['new']});});
