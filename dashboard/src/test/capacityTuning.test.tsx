import { afterEach, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import CapacityTuning from '@/pages/control/CapacityTuning';
import { fixtureInput } from '@/lib/capacity/fixtures';
import { NAV_SECTIONS, visiblePages } from '@/shell/nav';
import type { Me } from '@/lib/api';
const auth = vi.hoisted(() => ({ me: { role: 'ADMIN' } }));
vi.mock('@/auth/AuthContext', () => ({ useAuth: () => auth }));
afterEach(() => { vi.unstubAllGlobals(); auth.me.role = 'ADMIN'; });
function setup(snapshot = fixtureInput(new Date().toISOString()).readiness) {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify(snapshot), { status: 200 }));
  vi.stubGlobal('fetch', fetch);
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}><CapacityTuning /></QueryClientProvider>);
  return fetch;
}
it('reads the existing endpoint once with GET and never claims capacity qualification', async () => {
  const fetch = setup(); await screen.findByText('More evidence is needed');
  expect(fetch).toHaveBeenCalledTimes(1); expect(fetch.mock.calls[0][0]).toBe('/admin/control/operational-readiness');
  expect(fetch.mock.calls[0][1].method).toBe('GET'); expect(screen.getByText('not measured')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: /apply|launch|run calibration/i })).not.toBeInTheDocument();
});
it('computes mean occupancy from workload assumptions with no extra requests', async () => {
  const fetch = setup(); await screen.findByText('More evidence is needed');
  for (const [label, value] of [['Target requests / second', '50'], ['Streaming share (%)', '20'], ['Mean synchronous hold (s)', '0.5'], ['Mean streaming hold (s)', '10'], ['First-token goal (ms)', '2000'], ['Sync completion goal (ms)', '3000']]) fireEvent.change(screen.getByLabelText(label), { target: { value } });
  fireEvent.click(screen.getByRole('button', { name: 'Review assumptions' }));
  expect(await screen.findByText('120.00 slots')).toBeInTheDocument(); expect(fetch).toHaveBeenCalledTimes(1);
});
it('non-administrators cannot read instance observations', () => {
  auth.me.role = 'TENANT_ADMIN'; const fetch = setup();
  expect(screen.getByRole('alert')).toHaveTextContent('administrator'); expect(fetch).not.toHaveBeenCalled();
});
it('navigation excludes the page for a tenant administrator', () => {
  const control = NAV_SECTIONS.find(s => s.key === 'control')!;
  expect(visiblePages(control, { role: 'TENANT_ADMIN', workspaces: [] } as unknown as Me).some(p => p.path === '/control/capacity')).toBe(false);
});
it('malformed response produces a schema error instead of a safe badge', async () => {
  setup({ observedAt: 'not-time', sections: [] });
  expect(await screen.findByRole('alert')).toHaveTextContent('supported operational schema');
  expect(screen.queryByText('Ready to draft a measurement plan')).not.toBeInTheDocument();
});
it('reports stale observations as blockers', async () => {
  setup(fixtureInput('2020-01-01T00:00:00Z').readiness);
  expect(await screen.findByText('Resolve blockers before calibration')).toBeInTheDocument();
  expect(screen.getByText('Refresh the configuration snapshot')).toBeInTheDocument();
});
it('invalid file import preserves the previous observation and gives an error', async () => {
  setup(); await screen.findByText('More evidence is needed');
  const file = new File(['bad'], 'bad.json', { type: 'application/json' }); Object.defineProperty(file, 'text', { value: async () => 'bad' });
  fireEvent.change(screen.getByLabelText('Import capacity inspection'), { target: { files: [file] } });
  expect(await screen.findByRole('alert')).toHaveTextContent('previous inspection is unchanged');
  expect(screen.getByText('More evidence is needed')).toBeInTheDocument();
});
it('imports an allowlisted inspection without uploading it or accepting a PASS claim', async () => {
  const fetch = setup(); await screen.findByText('More evidence is needed');
  const raw = { ...fixtureInput(new Date().toISOString()), qualification: { pass: true }, secret: 'DO-NOT-DISPLAY' };
  const file = new File([JSON.stringify(raw)], 'input.json', { type: 'application/json' }); Object.defineProperty(file, 'text', { value: async () => JSON.stringify(raw) });
  fireEvent.change(screen.getByLabelText('Import capacity inspection'), { target: { files: [file] } });
  await waitFor(() => expect(screen.getByText('120.00 slots')).toBeInTheDocument());
  expect(screen.getByText('not measured')).toBeInTheDocument(); expect(screen.queryByText('DO-NOT-DISPLAY')).not.toBeInTheDocument(); expect(fetch).toHaveBeenCalledTimes(1);
});
it('rejects unsupported measured evidence without an extra network call', async()=>{
 const fetch=setup();await screen.findByText('More evidence is needed');
 const f=new File(['{}'],'measurement.json',{type:'application/json'});Object.defineProperty(f,'text',{value:async()=>'{"pass":true,"maxSafeRps":50000}'});
 fireEvent.change(screen.getByLabelText('Import calibration measurement'),{target:{files:[f]}});
 expect(await screen.findByRole('alert')).toHaveTextContent('Required evidence');expect(fetch).toHaveBeenCalledTimes(1);
 expect(screen.queryByText(/50000/)).not.toBeInTheDocument();
});
it('shows a reviewable configuration diff with rollback export and no apply action',async()=>{
 const fetch=setup();await screen.findByText('More evidence is needed');
 const text=JSON.stringify({baseSettingsHash:'a'.repeat(64),changes:[{key:'pointsman.intake.max-in-flight',before:256,after:128}]});
 const f=new File([text],'changes.json');Object.defineProperty(f,'text',{value:async()=>text});
 fireEvent.change(screen.getByLabelText('Import configuration proposal'),{target:{files:[f]}});
 expect(await screen.findByText('pointsman.intake.max-in-flight: 256 to 128')).toBeInTheDocument();
 expect(screen.getByRole('button',{name:'Export proposal and rollback'})).toBeInTheDocument();
 expect(screen.queryByRole('button',{name:/^apply|^run/i})).not.toBeInTheDocument();expect(fetch).toHaveBeenCalledTimes(1);
});
it('shows a paired measured point and its scope without claiming maximum capacity',async()=>{
 const fetch=setup();await screen.findByText('More evidence is needed');
 const raw=(await import('./fixtures/capacity-measurement.json')).default;
 const f=new File([JSON.stringify(raw)],'paired.json');Object.defineProperty(f,'text',{value:async()=>JSON.stringify(raw)});
 fireEvent.change(screen.getByLabelText('Import calibration measurement'),{target:{files:[f]}});
 expect(await screen.findByText(/Paired operating point reported/)).toHaveTextContent('operator-supplied; raw files not verified');
 expect(screen.getByText(/40 requests\/s: paired pass/)).toBeInTheDocument();
 expect(screen.getByText(/50 requests\/s: paired pass/)).toBeInTheDocument();
 expect(screen.getByText(/Not a maximum RPS, production, fleet or endurance certificate/)).toBeInTheDocument();
 expect(fetch).toHaveBeenCalledTimes(1);
});
