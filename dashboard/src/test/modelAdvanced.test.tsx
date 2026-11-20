import {it,expect,vi} from 'vitest';
import {render,screen} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {ModelAdvanced} from '@/components/registry/ModelAdvanced';
import {emptyModelDraft} from '@/pages/connect/modelLifecycle';
it('retains but permits explicit removal of effort when the selected adapter cannot carry it',async()=>{
 const change=vi.fn();render(<ModelAdvanced draft={{...emptyModelDraft('builtin'),capabilities:{reasoning_effort:'high',token_encoding:'o200k_base'}}} reasoningAllowed={false} change={change}/>);
 await userEvent.click(screen.getByText('Advanced model declarations'));expect(screen.getByLabelText('reasoning effort')).toBeDisabled();expect(change).not.toHaveBeenCalled();await userEvent.click(screen.getByRole('button',{name:'Clear retained reasoning declaration'}));expect(change).toHaveBeenCalledExactlyOnceWith({capabilities:{token_encoding:'o200k_base'}});
});
