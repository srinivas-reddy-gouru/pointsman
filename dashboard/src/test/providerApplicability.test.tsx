import userEvent from "@testing-library/user-event";
import {providers} from "@/lib/registry";
import {ApiError} from "@/lib/api";
import {it,expect,vi,afterEach} from 'vitest';
import {render,screen,cleanup} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {ProviderForm,emptyDraft} from '@/pages/connect/ProviderForm';
import type {AdapterType} from '@/lib/registry';
afterEach(cleanup);
it.each<AdapterType>(['openai_compatible','openai','anthropic','ollama'])('offers live client settings only for the adapter that consumes them: %s',adapter=>{
 render(<QueryClientProvider client={new QueryClient()}><ProviderForm initial={{...emptyDraft(),name:'fake',adapter_type:adapter,revision:'1',extra_headers:{'X-Organization':'team-a'}}} editingId="id" onDone={vi.fn()}/></QueryClientProvider>);
 expect(screen.getByRole('combobox',{name:'Adapter'})).toBeDisabled();
 const timeout=screen.getByLabelText('Timeout (ms)');
 if(adapter==='openai_compatible'){expect(timeout).not.toBeDisabled();expect(screen.getByLabelText('Non-secret extra headers')).toBeInTheDocument();}
 else{expect(timeout).toBeDisabled();expect(screen.queryByLabelText('Non-secret extra headers')).not.toBeInTheDocument();expect(screen.getByText(/deployment-owned Spring AI/)).toBeInTheDocument();}
});

it('does not save on a field click; a failed explicit save retains the draft and does not complete setup',async()=>{
 const edit=vi.spyOn(providers,'edit').mockRejectedValue(new ApiError(400,'Synthetic validation refusal',null,null));
 const done=vi.fn();
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{mutations:{retry:false}}})}><ProviderForm initial={{...emptyDraft(),name:'sample-provider',adapter_type:'openai_compatible',revision:'1',timeout_ms:'1500'}} editingId="sample-id" onDone={done}/></QueryClientProvider>);
 await userEvent.click(screen.getByLabelText('Timeout (ms)'));expect(edit).not.toHaveBeenCalled();
 await userEvent.clear(screen.getByLabelText('Timeout (ms)'));await userEvent.type(screen.getByLabelText('Timeout (ms)'),'1700');
 await userEvent.click(screen.getByRole('button',{name:/Save/}));
 expect(await screen.findByText('Synthetic validation refusal')).toBeVisible();
 expect(screen.getByLabelText('Timeout (ms)')).toHaveValue(1700);expect(done).not.toHaveBeenCalled();
 edit.mockRestore();
});
