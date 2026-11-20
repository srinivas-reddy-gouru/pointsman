#!/usr/bin/env node
// Node >=22.18. Offline by construction: no network/child-process/traffic/config mutation.
import { readFile, writeFile, stat } from 'node:fs/promises';
import { parseJson, parseInput, parseReadiness, parseWorkload, assess, makePlan, MAX_INPUT_BYTES } from '../../dashboard/src/lib/capacity/advisor.ts';
import { renderReport } from '../../dashboard/src/lib/capacity/html.ts';
import { inspectHost } from './host.mjs';
import { assessMeasurement } from '../../dashboard/src/lib/capacity/measurement.ts';
import { configurationProposal } from '../../dashboard/src/lib/capacity/proposal.ts';
import { verifyEvidence } from './evidence.mjs';

const usage = `Pointsman Capacity Advisor (read-only, offline)
  node tools/capacity/cli.mjs inspect --readiness FILE --out FILE [--gateway-container] [--disk-path PATH]
  node tools/capacity/cli.mjs assess --input FILE [--workload FILE] --out FILE
  node tools/capacity/cli.mjs report --input FILE [--workload FILE] --out FILE.html
  node tools/capacity/cli.mjs plan --input FILE [--workload FILE] --limits FILE --out FILE
  node tools/capacity/cli.mjs measure --input MEASUREMENT.json --evidence DIRECTORY --out FILE
  node tools/capacity/cli.mjs propose --input CHANGES.json --out FILE

inspect reads an exported /admin/control/operational-readiness JSON and this
collector's allocation. Use --gateway-container ONLY inside that container.
plan produces a NONEXECUTABLE draft for two synthetic repetitions. No command
generates traffic, applies config, certifies capacity or launches endurance.
Outputs are created exclusively; existing files are never overwritten.`;
const specs = {
  inspect: ['--readiness', '--out', '--gateway-container', '--disk-path'],
  assess: ['--input', '--workload', '--out'], report: ['--input', '--workload', '--out'],
  plan: ['--input', '--workload', '--limits', '--out'],
  measure: ['--input','--evidence','--out'], propose: ['--input','--out'],
};
async function load(file) {
  if (typeof file !== 'string') throw new Error('Required input file is missing');
  const s = await stat(file); if (!s.isFile() || s.size > MAX_INPUT_BYTES) throw new Error('Input must be a regular file no larger than 1 MiB');
  return parseJson(await readFile(file, 'utf8'));
}
try {
  const [command, ...args] = process.argv.slice(2);
  if (!command || command === '--help') { console.log(usage); process.exit(0); }
  if (!Object.hasOwn(specs, command)) throw new Error('Unknown command; use --help');
  const options = {};
  for (let i = 0; i < args.length; i++) {
    const key = args[i];
    if (!specs[command].includes(key) || Object.hasOwn(options, key)) throw new Error('Unknown or duplicate option');
    if (key === '--gateway-container') options[key] = true;
    else { const value = args[++i]; if (!value || value.startsWith('--')) throw new Error('Option requires a value'); options[key] = value; }
  }
  if (!options['--out']) throw new Error('--out is required');
  let result;
  if (command === 'inspect') result = parseInput({ schemaVersion: 1, readiness: parseReadiness(await load(options['--readiness'])),
    hardware: await inspectHost({ gatewayContainer: options['--gateway-container'] === true, diskPath: options['--disk-path'] ?? '.' }) });
  else if (command === 'measure') {
    const raw = await load(options['--input']);
    if (!options['--evidence']) throw new Error('Evidence directory required');
    const verification = await verifyEvidence(raw, options['--evidence']);
    result = { ...assessMeasurement(raw), verification };
  } else if (command === 'propose') result = configurationProposal(await load(options['--input']));
  else {
    const input = parseInput(await load(options['--input']));
    if (options['--workload']) input.workload = parseWorkload(await load(options['--workload']));
    result = command === 'plan' ? makePlan(input, await load(options['--limits'])) : command === 'report' ? renderReport(assess(input)) : assess(input);
  }
  await writeFile(options['--out'], typeof result === 'string' ? result : JSON.stringify(result, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
  console.log('Created read-only advisory output. No settings or workloads changed.');
} catch (e) {
  // Do not echo paths, raw JSON, API values or underlying OS errors with credentials.
  const known = e instanceof Error && !('code' in e) ? e.message : 'File operation refused; check paths, permissions and existing output';
  console.error(`Capacity advisor: ${known}`); process.exitCode = 2;
}
