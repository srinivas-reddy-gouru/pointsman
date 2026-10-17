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
