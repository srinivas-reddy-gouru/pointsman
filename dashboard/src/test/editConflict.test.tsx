import {it,expect,vi} from 'vitest';
import {render,screen} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import {EditConflict} from '@/components/registry/EditConflict';
import {ApiError} from '@/lib/api';
it('requires current-row review and a deliberate later submission; never auto retries or exposes headers',async()=>{
 const reviewed=vi.fn(),load=vi.fn().mockResolvedValue({revision:'new',enabled:false,extra_headers:{custom:'sentinel-do-not-expose'}});
 render(<EditConflict error={new ApiError(409,'changed',null,null)} load={load} onReviewed={reviewed}/>);
 expect(reviewed).not.toHaveBeenCalled();await userEvent.click(screen.getByRole('button',{name:'Load current row for review'}));await screen.findByText(/Nothing is submitted/);expect(screen.queryByText(/sentinel-do-not-expose/)).not.toBeInTheDocument();expect(reviewed).not.toHaveBeenCalled();await userEvent.click(screen.getByRole('button',{name:'Use reviewed revision; keep my draft'}));expect(reviewed).toHaveBeenCalledExactlyOnceWith('new');expect(load).toHaveBeenCalledTimes(1);
});

it('provider conflicts require explicit inspection of current non-secret headers before accepting a revision',async()=>{
 const reviewed=vi.fn(),load=vi.fn().mockResolvedValue({revision:'current',extra_headers:{'X-Organization':'current-team'}});
 render(<EditConflict allowHeaderInspection error={new ApiError(409,'changed',null,null)} load={load} onReviewed={reviewed}/>);
 await userEvent.click(screen.getByRole('button',{name:'Load current row for review'}));const useRevision=await screen.findByRole('button',{name:'Use reviewed revision; keep my draft'});expect(useRevision).toBeDisabled();expect(screen.queryByText(/current-team/)).not.toBeInTheDocument();await userEvent.click(screen.getByRole('button',{name:'Inspect current non-secret headers'}));expect(screen.getByText(/current-team/)).toBeInTheDocument();expect(useRevision).toBeEnabled();expect(reviewed).not.toHaveBeenCalled();
});
