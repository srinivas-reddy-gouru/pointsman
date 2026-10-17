import {OPERATIONAL_FIELDS,observationValue} from "@/lib/operationalPresentation";
import {useQuery} from '@tanstack/react-query';
import {useAuth} from '@/auth/AuthContext';
import {api} from '@/lib/api';
import {PageTitle} from '@/components/workspace/PageTitle';
import {QueryProblem,QueryLoading} from '@/components/observe/QueryStatus';
interface Readiness {observedAt:string;scope:string;sections:{title:string;source:string;status:string;values:Record<string,unknown>;guidance:string;documentation:string}[]}
export default function OperationalReadiness(){
 const {me}=useAuth();const q=useQuery({queryKey:['operational-readiness'],queryFn:()=>api<Readiness>('/admin/control/operational-readiness'),enabled:me?.role==='ADMIN',refetchOnWindowFocus:false});
 if(me?.role!=='ADMIN')return <p role="alert">Operational readiness requires a gateway administrator.</p>;
 return <div className="space-y-5"><PageTitle page="readiness">Operational readiness</PageTitle><p className="text-sm text-ink-soft">Effective values and cached observations from this instance. Changes are deployment managed. Reading this page performs no probes, refresh, recovery or provider calls.</p>{q.isPending?<QueryLoading label="Reading operational holders..."/>:q.isError?<QueryProblem title="Operational observations unavailable" onRetry={()=>void q.refetch()}/>:<><p className="text-xs">Observed {q.data.observedAt}  |  {q.data.scope}</p>{q.data.sections.map(s=><section className="collection-toolbar space-y-3" key={s.title}><h2 className="font-semibold">{s.title}</h2><p className="text-xs text-ink-soft">{s.status}  |  {s.source}</p><dl className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">{Object.entries(s.values).map(([k,v])=><div key={k} className="min-w-0"><dt className="text-xs text-ink-soft break-words">{OPERATIONAL_FIELDS[k]?.label??k.replace(/([a-z])([A-Z])/g,'$1 $2')}</dt><dd className="text-sm break-words">{observationValue(k,v)}</dd></div>)}</dl><p className="text-xs">{s.guidance}</p><p className="text-xs text-ink-soft">Runbook: {s.documentation}</p></section>)}</>}</div>;
}
