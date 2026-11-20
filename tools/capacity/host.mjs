import { readFile, statfs } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

export function cpuSetCount(text) {
  if (!text?.trim()) return null;
  const ranges = [];
  for (const part of text.trim().split(',')) {
    if (!/^\d+(?:-\d+)?$/.test(part)) return null;
    const [start, end = start] = part.split('-').map(Number);
    if (end < start || end > 1000000) return null;
    ranges.push([start, end]);
  }
  ranges.sort((a, b) => a[0] - b[0]);
  let count = 0, last = -1;
  for (const [start, end] of ranges) { count += Math.max(0, end - Math.max(start, last + 1) + 1); last = Math.max(last, end); }
  return count || null;
}
export function quotaCount(text) {
  const parts = text?.trim().split(/\s+/);
  if (!parts || parts.length !== 2 || parts[0] === 'max') return null;
  const [quota, period] = parts.map(Number);
  return Number.isFinite(quota) && Number.isFinite(period) && quota > 0 && period > 0 ? quota / period : null;
}
const read = async name => { try { return await readFile(name, 'utf8'); } catch { return null; } };
export function cgroupDirectory(cgroup, mountinfo) {
  const current = cgroup?.split('\n').find(x => x.startsWith('0::'))?.slice(3);
  if (!current) return null;
  for (const line of mountinfo?.split('\n') ?? []) {
    if (!line.includes(' - cgroup2 ')) continue;
    const fields = line.split(' '); const root = fields[3], mount = fields[4];
    // Encoded/ambiguous mount paths are unsupported, not guessed.
    if (!root || !mount || /\\/.test(root + mount) || !current.startsWith('/')) continue;
    if (current !== '/' && root !== '/' && current !== root && !current.startsWith(root + '/')) continue;
    const relative = current === '/' ? '' : root === '/' ? current.slice(1) : current.slice(root.length).replace(/^\//, '');
    const dir = path.resolve(mount, relative);
    if (dir !== mount && !dir.startsWith(mount + '/')) return null;
    return { dir, mount };
  }
  return null;
}
export async function inspectHost({ gatewayContainer = false, diskPath = '.', readText = read, platform = os.platform() } = {}) {
  let cpuLimit = null, memoryLimitBytes = null;
  if (platform === 'linux') {
    const location = cgroupDirectory(await readText('/proc/self/cgroup'), await readText('/proc/self/mountinfo'));
    if (location) {
      const quotas = [], memory = [], cpus = [];
      let dir = location.dir;
      for (let depth = 0; depth < 64; depth++) {
        const quota = quotaCount(await readText(path.join(dir, 'cpu.max'))); if (quota !== null) quotas.push(quota);
        const count = cpuSetCount(await readText(path.join(dir, 'cpuset.cpus.effective'))); if (count !== null) cpus.push(count);
        const raw = await readText(path.join(dir, 'memory.max'));
        if (raw && /^\d+\s*$/.test(raw) && Number(raw) > 0 && Number(raw) < 1e15) memory.push(Number(raw));
        if (dir === location.mount) break;
        dir = path.dirname(dir);
      }
      const limits = [...quotas, ...cpus, os.availableParallelism()];
      cpuLimit = quotas.length || cpus.length ? Math.min(...limits) : null;
      memoryLimitBytes = memory.length ? Math.min(...memory, os.totalmem()) : null;
    }
  }
  let availableDiskBytes = null;
  try { const s = await statfs(diskPath); availableDiskBytes = s.bavail * s.bsize; } catch { /* visibly unknown */ }
  return { scope: gatewayContainer ? 'gateway-container' : 'collector-process', platform,
    cpuLimit, memoryLimitBytes, availableDiskBytes, observedAt: new Date().toISOString() };
}
