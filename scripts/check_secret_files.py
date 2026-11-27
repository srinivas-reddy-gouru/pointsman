#!/usr/bin/env python3
"""Refuse tracked runtime secret files. Run alongside the release's content/history secret scan."""
import subprocess
from pathlib import PurePosixPath

def forbidden(path):
    p = PurePosixPath(path)
    template = path == 'docker/.env.example'
    return ((p.name == '.env' or p.name.startswith('.env.')) and not template
            or p.suffix in ('.key', '.pem', '.p12', '.pfx')
            or p.name == 'credentials.json' or 'pointsman-data' in p.parts)

if __name__ == '__main__':
    root = subprocess.check_output(['git', 'rev-parse', '--show-toplevel'], text=True).strip()
    files = subprocess.check_output(['git', '-C', root, 'ls-files', '-z'], text=True).split('\0')
    bad = [p for p in files if p and forbidden(p)]
    for p in bad: print('Refused tracked secret/runtime path: ' + p)
    if bad: raise SystemExit(1)
    print('Tracked secret-file path check passed; content/history scan is still required.')
