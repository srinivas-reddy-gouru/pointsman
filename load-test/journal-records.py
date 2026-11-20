#!/usr/bin/env python3
"""Strict legacy/epoch journal inventory. Live counts are observations, not atomic snapshots.
For a downgrade, stop the gateway and use drain: it holds the POSIX lock used by FileChannel.
No record, quarantine, temporary file or unknown entry may be silently treated as drained.
"""
import argparse
import contextlib
import fcntl
import fnmatch
import hashlib
import os
from pathlib import Path
import re
import stat
import sys
import time


def inventory(root):
    root = Path(root)
    if not stat.S_ISDIR(root.lstat().st_mode):
        raise ValueError(f'not a real journal directory: {root}')
    found = []
    def visit(directory, level):
        for p in sorted(directory.iterdir()):
            mode = p.lstat().st_mode
            if stat.S_ISDIR(mode) and level == 0 and (re.fullmatch(r's[0-9a-f]{2}', p.name) or p.name in ('q', 'a')):
                visit(p, 1)
            elif stat.S_ISREG(mode):
                if p.parent.name == 'q' and p.parent != root:
                    found.append((p, 'quarantine'))
                elif p.parent.name == 'a' and p.parent != root:
                    # Step 3, B4: held settlement evidence an operator archived after attesting it: resolved, never
                    # replayed, still evidence (a drain refuses it, as it refuses quarantine)
                    found.append((p, 'archived'))
                elif p.parent == root and p.name == 'journal.lock':
                    found.append((p, 'lock'))
                elif p.name.endswith('.unreadable'):
                    found.append((p, 'quarantine'))
                elif p.name.endswith(('.json', '.intent', '.reservation', '.tmp')):
                    found.append((p, p.suffix[1:]))
                else:
                    raise ValueError(f'unknown journal entry: {p}')
            else:
                raise ValueError(f'unknown directory, symlink or special entry: {p}')
    visit(root, 0)
    return found


def selected(p, kind, selector):
    dispatch = '.dispatch.' in p.name
    return {
        'all': kind != 'lock',
        'pending': kind in ('json', 'intent', 'reservation'),
        'request': kind in ('json', 'intent', 'reservation') and not dispatch,
        'dispatch': kind in ('json', 'intent') and dispatch,
        'intent': kind == 'intent',
        'settled': kind == 'json',
        'request-settled': kind == 'json' and not dispatch,
        'request-intent': kind == 'intent' and not dispatch,
        'dispatch-intent': kind == 'intent' and dispatch,
        'quarantine': kind == 'quarantine',
        'archived': kind == 'archived',
    }[selector]


@contextlib.contextmanager
def exclusive(root):
    # O_NOFOLLOW: never lock an attacker-selected file. Existing lock only; no mutation/creation.
    fd = os.open(Path(root) / 'journal.lock', os.O_RDWR | os.O_NOFOLLOW)
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise ValueError('journal lock is not regular')
        fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('mode', choices=['count', 'paths', 'names', 'manifest', 'drain'])
    parser.add_argument('--selector', default='pending', choices=['all', 'pending', 'request', 'dispatch',
        'intent', 'settled', 'request-settled', 'request-intent', 'dispatch-intent', 'quarantine', 'archived'])
    parser.add_argument('--name', default='*')
    args = parser.parse_args()
    if args.mode == 'drain':
        with exclusive(args.root):
            remaining = [(p, k) for p, k in inventory(args.root) if k != 'lock']
            if remaining:
                raise ValueError(f'NOT DRAINED: {len(remaining)} obligations/evidence files remain')
            print('DRAINED; exclusive journal lock held during inspection. Keep gateway stopped for downgrade.')
        return
    # A live maintenance rename/rmdir can race enumeration. Bounded retries; never substitute zero.
    for attempt in range(3):
        try:
            records = inventory(args.root)
            break
        except FileNotFoundError:
            if attempt == 2:
                raise
            time.sleep(0.01)
    if args.mode == 'manifest':
        # Stopped/frozen capture only. Relative names preserve the exact layout on restore.
        for p, kind in records:
            print(f'{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.relative_to(args.root)}')
        return
    paths = [p for p, k in records if selected(p, k, args.selector) and fnmatch.fnmatchcase(p.name, args.name)]
    if args.mode == 'count':
        print(len(paths))
    else:
        for p in paths:
            print(p.name if args.mode == 'names' else p)


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError) as error:
        print(f'journal inspection refused: {error}', file=sys.stderr)
        sys.exit(2)
