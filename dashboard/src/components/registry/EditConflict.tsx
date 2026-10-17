import {useState} from 'react';
import {Button} from '@/components/ui/button';
import {ApiError} from '@/lib/api';
export function EditConflict({error,load,onReviewed,allowHeaderInspection=false}:{error:unknown;load:()=>Promise<{revision?:string}>;onReviewed:(revision:string)=>void;allowHeaderInspection?:boolean}) {
 const [showHeaders,setShowHeaders]=useState(false);
 const [current,setCurrent]=useState<{revision?:string}|null>(null),[failure,setFailure]=useState('');
 if(!(error instanceof ApiError)||error.status!==409)return null;
 return <section className="space-y-2 border border-warn rounded-xl p-3" role="alert"><p>Your draft is retained. Another writer changed this row. Review current values before submitting again.</p><Button type="button" variant="outline" onClick={async()=>{try{setCurrent(await load());setShowHeaders(false);setFailure('');}catch{setFailure('Could not load current row. Try again.');}}}>Load current row for review</Button>{failure&&<p>{failure}</p>}{current&&<><pre className="max-h-60 overflow-auto text-xs whitespace-pre-wrap">{JSON.stringify(current,(key,value)=>key==='extra_headers'&&!showHeaders?Object.fromEntries(Object.keys(value??{}).map(name=>[name,'Value withheld until explicit inspection'])):value,2)}</pre>{allowHeaderInspection&&<Button type="button" variant="outline" onClick={()=>setShowHeaders(true)}>Inspect current non-secret headers</Button>}<Button type="button" disabled={!current.revision||(allowHeaderInspection&&!showHeaders)} onClick={()=>{onReviewed(current.revision!);setCurrent(null);}}>Use reviewed revision; keep my draft</Button><p className="text-xs">Nothing is submitted until you press Save changes again. Compare all affected fields; cancel and reopen to replace your draft with current values.</p></>}</section>;
}
