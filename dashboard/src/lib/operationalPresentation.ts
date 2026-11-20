/** Reviewed presentation only; these observations never become editable/exportable settings. */
export const OPERATIONAL_FIELDS:Record<string,{label:string;unit?:string}>={
 activeCapacity:{label:'Concurrent tokenization capacity',unit:'slots'},waitingCapacity:{label:'Waiting tokenization capacity',unit:'requests'},waitMs:{label:'Tokenizer admission wait',unit:'ms'},
 firstEventMs:{label:'First event deadline',unit:'ms'},idleMs:{label:'Idle deadline after each chunk',unit:'ms'},totalSseMs:{label:'Total SSE lifetime',unit:'ms'},
 maxEntries:{label:'Journal entry ceiling',unit:'entries'},ioConcurrency:{label:'Journal I/O concurrency',unit:'operations'},admissionWaitingQ:{label:'Journal admission queue (Q)',unit:'waiting requests'},intakeMaxInFlight:{label:'Request intake capacity',unit:'requests'},
 tokenWindow:{label:'Embedder input window',unit:'embedder tokens'},dimension:{label:'Embedding dimensions'},identity:{label:'Embedder identity'},ready:{label:'Embedder ready'},mode:{label:'Configured mode'},
 failureMode:{label:'Budget failure mode'},redisEnabled:{label:'Redis holder enabled'},configuredEndpointsDiffer:{label:'Configured counter/cache endpoints differ'},physicalStoreSeparation:{label:'Physical store separation'},storeCheckFenceActive:{label:'Store-check fence active'},passing:{label:'Last store check passed'},stale:{label:'Store check stale'},lastCheckAgeMs:{label:'Last store-check age',unit:'ms'},
 l1MaxWeightBytes:{label:'Effective L1 estimated memory ceiling',unit:'bytes'},l1ConfiguredMaxWeightBytes:{label:'Configured L1 ceiling',unit:'bytes'},maxDocuments:{label:'L2 document write ceiling',unit:'documents'},documents:{label:'Last observed documents'},writesAdmitted:{label:'L2 writes admitted'},storeChecksPassing:{label:'Last cache store check passed'},reason:{label:'Write-guard reason'},
 tracerPresent:{label:'Tracer bean present'},gatewayContentCapture:{label:'Gateway capped content capture'},captureMaxBytesPerSide:{label:'Capture ceiling per side',unit:'bytes'},collectorDelivery:{label:'Collector delivery'},
 lastSuccessAgeMs:{label:'Last successful learner parameter fetch',unit:'ms'},pollingDegraded:{label:'Gateway parameter polling degraded'},learnerSettings:{label:'Learner configuration source'},version:{label:'Held parameter version'},durableState:{label:'Journal durability observation'},enabled:{label:'Configured enabled'},active:{label:'Active work'},queued:{label:'Queued work'},waiting:{label:'Waiting work'},
};
export function observationValue(key:string,value:unknown):string{
 if(value===null||value===undefined)return 'Unknown';
 if(typeof value==='number'&&value===-1&&(key.endsWith('AgeMs')||key==='version'||key==='documents'))return 'Not observed';
 if(key==='tokenWindow'&&value===2147483647)return 'Unbounded';
 if(typeof value==='boolean')return value?'Yes':'No';
 return String(value)+(OPERATIONAL_FIELDS[key]?.unit?' '+OPERATIONAL_FIELDS[key].unit:'');
}
