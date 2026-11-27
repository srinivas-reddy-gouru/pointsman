#!/usr/bin/env python3
"""Verify preloaded OCI content, not registry availability. Never pulls or pushes."""
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tarfile

# Verification must not add __pycache__ to the sealed deployment bundle.
sys.dont_write_bytecode = True


def read_archive(stream):
    blobs = {}
    seen = set()
    sizes = {}
    with tarfile.open(fileobj=stream, mode='r|') as archive:
        for member in archive:
            if not member.name.startswith('blobs/sha256/'):
                continue
            key = member.name.removeprefix('blobs/sha256/')
            if len(key) != 64 or any(c not in '0123456789abcdef' for c in key):
                raise ValueError('Invalid OCI blob name')
            if not member.isfile() or key in seen:
                raise ValueError('Duplicate or non-regular OCI blob')
            seen.add(key)
            h = hashlib.sha256(); small = bytearray()
            with archive.extractfile(member) as source:
                for chunk in iter(lambda: source.read(1024 * 1024), b''):
                    h.update(chunk)
                    if member.size <= 4 * 1024 * 1024:
                        small.extend(chunk)
            if h.hexdigest() != key:
                raise ValueError('OCI blob content does not match digest')
            sizes['sha256:' + key] = member.size
            if small[:1] == b'{':
                blobs['sha256:' + key] = bytes(small)
    return blobs, sizes


def verify_graph(root, blobs, sizes):
    visited = set()
    def walk(digest, expected_size=None):
        if digest not in sizes or (expected_size is not None and sizes[digest] != expected_size):
            raise ValueError('Missing OCI object or descriptor size mismatch: ' + digest)
        if digest in visited:
            return
        visited.add(digest)
        if digest not in blobs:
            return
        obj = json.loads(blobs[digest])
        children = obj.get('manifests', []) + obj.get('layers', [])
        if 'config' in obj and isinstance(obj['config'], dict) and 'digest' in obj['config']:
            children += [obj['config']]
        for child in children:
            walk(child['digest'], child['size'])
    walk(root)
    return len(visited)


def main(digests, prefix, output):
    spec = importlib.util.spec_from_file_location('publication', Path(__file__).with_name('publication_verify.py'))
    publication = importlib.util.module_from_spec(spec); spec.loader.exec_module(publication)
    doc = json.loads(Path(digests).read_text())
    rows = []
    if not doc.get('images') or doc['jar']['image'] not in doc['images']:
        raise ValueError('Incomplete image inventory')
    for name, record in sorted(doc['images'].items()):
        ref = prefix + '-' + name + '@' + record['index']
        # Exact deployment references must resolve, not just an unrelated local tag.
        inspect = json.loads(subprocess.check_output(['docker', 'image', 'inspect', ref], timeout=60))[0]
        backend = publication.image_store()
        identity = publication.pull_rows(name, record, ref, backend, inspect['Id'], inspect.get('RepoDigests', []))
        if not all(r['pass'] for r in identity):
            raise ValueError('Local image identity mismatch: ' + name)
        proc = subprocess.Popen(['docker', 'image', 'save', ref], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        try:
            blobs, sizes = read_archive(proc.stdout)
            proc.stdout.close()
            if proc.wait(timeout=120) != 0:
                raise ValueError('Local image export failed: ' + name)
        finally:
            if proc.poll() is None:
                proc.kill(); proc.wait()
        objects = verify_graph(record['index'], blobs, sizes)
        actual = publication.describe(name, record['index'], blobs.__getitem__)
        if actual != record:
            raise ValueError('Local OCI graph differs from approved image: ' + name)
        rows.append({'image': name, 'pass': True, 'index': record['index'], 'objects_hashed': len(sizes), 'reachable_objects': objects})
        if name == doc['jar']['image'] and publication.docker_jar_sha(ref) != doc['jar']['sha256']:
            raise ValueError('Embedded gateway JAR mismatch')
    result = {'pass': True, 'mode': 'preloaded-local-OCI', 'registry_verified': False, 'checks': rows, 'jar_verified': True}
    Path(output).write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps({'pass': True, 'images': len(rows), 'mode': result['mode']}))


if __name__ == '__main__':
    if len(sys.argv) != 4:
        raise SystemExit('usage: local_image_verify.py DIGESTS PREFIX OUTPUT')
    main(*sys.argv[1:])
