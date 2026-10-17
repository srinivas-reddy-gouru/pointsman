import {useRegistryPage} from '@/lib/useRegistryPage';
import {models} from '@/lib/registry';
import {CollectionBrowser} from '@/components/workspace/CollectionBrowser';
export function ModelIdSuggestions({onSelect}:{onSelect:(id:string)=>void}){
 const c=useRegistryPage('models',models.page);
 return <details className="text-xs mt-2"><summary className="cursor-pointer">Find a registered model</summary><CollectionBrowser collection={c} label="model references"/>{c.query.isError?<p role="alert">Could not load suggestions. The server will still validate the complete submission.</p>:<div className="max-h-48 overflow-auto">{c.visible.map(m=><button type="button" className="block text-left w-full p-2 hover:bg-surface focus-visible:ring-2" key={m.id} onClick={()=>onSelect(m.model_id)}>{m.model_id} ({m.provider_name}; {m.lifecycle??'ACTIVE'})</button>)}</div>}<p>Suggestions are paged. A selected ID is retained independently and validated by the server.</p></details>;
}
