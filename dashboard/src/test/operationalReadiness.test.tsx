import {it,expect,vi,afterEach} from 'vitest';
import {render,screen,cleanup} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import OperationalReadiness from '@/pages/control/OperationalReadiness';
import {observationValue} from '@/lib/operationalPresentation';
const auth=vi.hoisted(()=>({me:{role:'ADMIN'}}));vi.mock('@/auth/AuthContext',()=>({useAuth:()=>auth}));
afterEach(()=>{cleanup();vi.unstubAllGlobals();auth.me.role='ADMIN';});
it('reads once, renders real non-default units and unknown observations without actions',async()=>{
 const fetch=vi.fn().mockResolvedValue(new Response(JSON.stringify({observedAt:'fixture-time',scope:'this instance',sections:[{title:'Streaming limits',status:'effective',source:'actual holder fixture',values:{idleMs:45678,lastCheckAgeMs:-1,collectorDelivery:null},guidance:'Deployment managed.',documentation:'runbook'}]}),{status:200}));vi.stubGlobal('fetch',fetch);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:false}}})}><OperationalReadiness/></QueryClientProvider>);
 await screen.findByText('45678 ms');expect(screen.getByText('Not observed')).toBeInTheDocument();expect(screen.getByText('Unknown')).toBeInTheDocument();expect(screen.queryByRole('button',{name:/recover|refresh|probe|save/i})).not.toBeInTheDocument();expect(fetch).toHaveBeenCalledTimes(1);expect(fetch.mock.calls[0][1].method).toBe('GET');
});
it('does not request operator observations for a tenant',()=>{auth.me.role='TENANT_ADMIN';const fetch=vi.fn();vi.stubGlobal('fetch',fetch);render(<QueryClientProvider client={new QueryClient()}><OperationalReadiness/></QueryClientProvider>);expect(screen.getByRole('alert')).toHaveTextContent('administrator');expect(fetch).not.toHaveBeenCalled();expect(observationValue('tokenWindow',2147483647)).toBe('Unbounded');expect(observationValue('enabled',false)).toBe('No');});
