#!/usr/bin/env python3
"""Assemble a local, unpublished installer package around an unchanged v1 bundle."""
import argparse
import hashlib
import importlib.machinery
import importlib.util
from pathlib import Path
import shutil
import os
import re

HERE = Path(__file__).resolve().parent
loader = importlib.machinery.SourceFileLoader('pointsman_installer', str(HERE / 'pointsman'))
spec = importlib.util.spec_from_loader(loader.name, loader)
installer = importlib.util.module_from_spec(spec); loader.exec_module(installer)

def build(bundle, output, bundle_sha256):
    bundle = bundle.resolve(); output = output.absolute()
    if not re.fullmatch('[a-f0-9]{64}', bundle_sha256):
        raise ValueError('Supply the reviewed full SHA-256 of bundle/SHA256SUMS.')
    if hashlib.sha256((bundle/'SHA256SUMS').read_bytes()).hexdigest() != bundle_sha256:
        raise ValueError('Bundle manifest differs from the reviewed digest.')
    installer.BASE_SUMS = bundle_sha256
    installer.verify_bundle(bundle)
    if output.exists(): raise ValueError('Output already exists; choose a fresh package directory.')
    if output == bundle or bundle in output.parents: raise ValueError('Output must be outside the original bundle.')
    output.mkdir(mode=0o755)
    shutil.copytree(bundle, output / 'bundle')
    source = (HERE / 'pointsman').read_text()
    if source.count('__BUNDLE_SHA256__') != 1: raise ValueError('Installer pin placeholder is not unique.')
    (output / 'pointsman').write_text(source.replace('__BUNDLE_SHA256__', bundle_sha256))
    (output / 'pointsman').chmod(0o755)
    shutil.copy2(HERE / 'README.md', output / 'README.md')
    paths = sorted(p for p in output.rglob('*') if p.is_file())
    (output / 'SHA256SUMS').write_text(''.join(hashlib.sha256(p.read_bytes()).hexdigest() + '  ' + str(p.relative_to(output)) + '\n' for p in paths))
    installer.verify_bundle(output / 'bundle')
    return len(paths)

if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--bundle', type=Path, required=True); p.add_argument('--output', type=Path, required=True)
    p.add_argument('--bundle-sha256', required=True, help='reviewed SHA-256 of bundle/SHA256SUMS; never inferred')
    args = p.parse_args()
    print('Prepared %s checksummed files; nothing published or started.' % build(args.bundle, args.output, args.bundle_sha256))
