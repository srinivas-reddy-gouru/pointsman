import pathlib,json
def package_entry(root,version):
 d=json.loads((root/'package.json').read_text());assert d['name']=='pnpm' and d['version']==version
 rel=pathlib.PurePosixPath(d['bin']['pnpm']);assert not rel.is_absolute() and '..' not in rel.parts
 p=root/rel;assert p.is_file() and p.resolve().is_relative_to(root.resolve());assert p.read_bytes().startswith(b"# pnpm")
 return p
