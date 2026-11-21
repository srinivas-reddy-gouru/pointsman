import pathlib,json,zipfile,hashlib,urllib.request,stat
R=pathlib.Path(__file__).resolve().parent
def sha(p):return hashlib.file_digest(p.open('rb'),'sha256').hexdigest()
def prepare(out):
 out.mkdir();rows=json.loads((R/'packages.json').read_text());receipts=[]
 for r in rows:
  p=out/(r['id']+'.zip')
  with urllib.request.urlopen(r['source'],timeout=120) as src,p.open('wb') as dst:
   total=0
   while b:=src.read(1048576):
    total+=len(b);assert total<100000000;dst.write(b)
  assert sha(p)==r['sha256'],'archive identity'
  with zipfile.ZipFile(p) as z:
   names=z.namelist();assert len(names)==len(set(names)),'duplicate zip member'
   assert all(not pathlib.PurePosixPath(x).is_absolute() and '..' not in pathlib.PurePosixPath(x).parts and pathlib.PurePosixPath(x).parts[0]==r['id'] for x in names),'zip scope'
   manifest=z.read(r['id']+'/MANIFEST.txt').decode();assert '-----BEGIN PGP SIGNED MESSAGE-----' in manifest and '-----BEGIN PGP SIGNATURE-----' in manifest
   d=json.loads(manifest[manifest.index('{'):manifest.index('-----BEGIN PGP SIGNATURE-----')].strip());assert d['plugin']==r['id'] and d['version']==r['version'].removeprefix('v')
   expected={r['id']+'/'+k:v for k,v in d['files'].items()};actual={x:hashlib.sha256(z.read(x)).hexdigest() for x in names if not x.endswith('/') and not x.endswith('/MANIFEST.txt')};assert actual==expected,'signed payload hashes'
   config=json.loads(z.read(r['id']+'/plugin.json'));assert config['id']==r['id'] and config['info']['version']==d['version']
   for m in z.infolist():
    dest=out/'plugins'/m.filename
    if m.is_dir():dest.mkdir(parents=True,exist_ok=True);continue
    mode=m.external_attr>>16;assert not stat.S_ISLNK(mode),'zip symlink'
    dest.parent.mkdir(parents=True,exist_ok=True);dest.write_bytes(z.read(m));dest.chmod(0o755 if mode&0o111 else 0o644)
   binary=out/'plugins'/r['binary'];assert binary.is_file();binary.chmod(0o755)
   receipts.append({'id':r['id'],'version':d['version'],'files':len(expected),'archive':r['sha256'],'signature_verification':'pending actual Grafana; no bypass'})
 (out/'PACKAGES.json').write_text(json.dumps(receipts,indent=2)+'\n')
if __name__=='__main__':
 import sys
 prepare(pathlib.Path(sys.argv[1]))
