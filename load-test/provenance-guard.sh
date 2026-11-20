#!/usr/bin/env bash
# Admission requires an identifiable checkout. Shutdown records drift but MUST still clean up.
# Startup evidence is exclusive-create: neither a second up nor down may rewrite it.
provenance_guard() { provenance_check "$1" "$2" start; }
provenance_verify() { provenance_check "$1" "$2" end; }
provenance_check() {
  python3 - "$1" "$2" "$3" <<'PY'
import datetime, json, pathlib, subprocess, sys
root, evidence, mode = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3]
def git(*args):
    return subprocess.check_output(['git', '-C', str(root), *args], stderr=subprocess.PIPE).decode().strip()
# Only generated artifacts, not arbitrary ignored files, are exempt from source checks.
outputs = ('gateway/target/', 'load-test/target/', 'load-test/out/', 'dashboard/node_modules/',
           'dashboard/dist/', 'dashboard/.vite/', 'policy-service/.venv/')
metadata = {'source-commit.txt', 'source-tree.txt', 'load-test/.gateway-pids',
            'gateway/.mvn/wrapper/maven-wrapper.jar'}
def output(path):
    return path in metadata or path.startswith(outputs) or (
        '__pycache__' in pathlib.PurePosixPath(path).parts and path.endswith('.pyc'))
try:
    head, tree = git('rev-parse', 'HEAD'), git('rev-parse', 'HEAD^{tree}')
    dirty = git('status', '--porcelain', '--untracked-files=no')
    # Include ignored files: .gitignore is not a build-input boundary.
    untracked = [p for p in git('ls-files', '--others', '-z').split('\0') if p and not output(p)]
    problems = []
    if dirty: problems.append('uncommitted changes to tracked files: ' + dirty)
    if untracked: problems.append('unexpected untracked inputs: ' + ', '.join(untracked[:20]))
    for name, expected in [('source-commit.txt', head), ('source-tree.txt', tree)]:
        path = root / name
        if path.exists() and path.read_text().strip() != expected:
            problems.append(name + ' disagrees with the checkout')
    identity = dict(commit=head, tree=tree, checkout=str(root.resolve()))
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    evidence.mkdir(parents=True, exist_ok=True)
    if mode == 'start':
        if (evidence/'PROVENANCE.json').exists() or (evidence/'PROVENANCE.txt').exists():
            problems.append('startup provenance already exists; use a fresh evidence directory')
        if problems: raise ValueError('; '.join(problems))
        record = dict(identity, verified_at=now, tracked_changes=False, unexpected_inputs=[])
        with (evidence/'PROVENANCE.json').open('x') as f: json.dump(record, f, indent=2)
        with (evidence/'PROVENANCE.txt').open('x') as f:
            f.write('PROVENANCE verified before traffic\n' + json.dumps(record, indent=2) + '\n')
        print('provenance: commit ' + head + ', clean source inputs')
    else:
        original = json.loads((evidence/'PROVENANCE.json').read_text())
        if any(original.get(k) != v for k,v in identity.items()):
            problems.append('checkout identity changed since startup')
        record = dict(identity, checked_at=now, problems=problems)
        # A separate end record cannot replace the startup identity.
        with (evidence/'PROVENANCE-END.json').open('w') as f: json.dump(record, f, indent=2)
        if problems: raise ValueError('; '.join(problems))
        print('provenance unchanged since startup')
except (OSError, subprocess.CalledProcessError, ValueError) as exc:
    print('REFUSED provenance: ' + str(exc), file=sys.stderr)
    sys.exit(1)
PY
}
