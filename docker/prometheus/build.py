"""Rebuild both Prometheus UIs and binaries from checksum-pinned release inputs."""
import base64,hashlib,json,os,pathlib,platform,shutil,subprocess,sys,tarfile
from package_entry import package_entry
R=pathlib.Path(__file__).resolve().parent

def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def unpack(archive,root):
 root.mkdir()
 with tarfile.open(archive) as t:
  for m in t:
   q=pathlib.PurePosixPath(m.name)
   assert not q.is_absolute() and '..' not in q.parts
   m.name=str(pathlib.PurePosixPath(*q.parts[1:]))
   if m.name!='.':t.extract(m,root,filter='data')
def run(args,**kw):subprocess.run(args,check=True,**kw)
def download(url,path,expected,algorithm='sha256'):
 run(['curl','--fail','--location','--silent','--show-error','--max-time','300',url,'-o',str(path)])
 if algorithm=='sha256':assert sha(path)==expected,(path,'checksum')
 else:assert 'sha512-'+base64.b64encode(hashlib.sha512(path.read_bytes()).digest()).decode()==expected

def main():
 assert platform.system()=='Linux' and platform.machine()=='x86_64','qualified target is Linux amd64'
 o=pathlib.Path(sys.argv[1]).resolve();o.mkdir();pins=json.loads((R/'pins.json').read_text())
 download('https://codeload.github.com/prometheus/prometheus/tar.gz/'+pins['commit'],o/'source.tar.gz',pins['source_sha256']);unpack(o/'source.tar.gz',o/'source')
 download('https://go.dev/dl/go'+pins['go_version']+'.linux-amd64.tar.gz',o/'go.tar.gz',pins['go_sha256']);unpack(o/'go.tar.gz',o/'go')
 download('https://nodejs.org/dist/'+pins['node_version']+'/node-'+pins['node_version']+'-linux-x64.tar.xz',o/'node.tar.xz',pins['node_sha256']);unpack(o/'node.tar.xz',o/'node')
 download(pins['pnpm_tarball'],o/'pnpm.tgz',pins['pnpm_integrity'],'sha512');unpack(o/'pnpm.tgz',o/'pnpm')
 entry=package_entry(o/'pnpm',pins['pnpm_version']);wrapper=o/'node/bin/pnpm';wrapper.write_text('#!/bin/sh\nexec /bin/sh '+str(entry)+' "$@"\n');wrapper.chmod(0o755)
 env=os.environ.copy();env.update(HOME=str(o),USER='root',SHELL='/bin/bash',PATH=str(o/'node/bin')+':'+str(o/'go/bin')+':/usr/bin:/bin',GOTOOLCHAIN='local',GOCACHE=str(o/'go-cache'),GOMODCACHE=str(o/'go-modules'),GOPATH=str(o/'go-path'),GOMAXPROCS='4',CGO_ENABLED='0',GIT_CONFIG_NOSYSTEM='1',GIT_CONFIG_GLOBAL='/dev/null',CI='true',npm_config_store_dir=str(o/'pnpm-store'))
 s=o/'source';ui=s/'web/ui'
 for name in ['go.mod','go.sum']:shutil.copy2(R/name,s/name)
 locks={str(p.relative_to(s)):sha(p) for p in [ui/'pnpm-lock.yaml',ui/'react-app/pnpm-lock.yaml',s/'go.mod',s/'go.sum']}
 run(['pnpm','install','--frozen-lockfile'],cwd=ui,env=env)
 run(['pnpm','install','--frozen-lockfile'],cwd=ui/'react-app',env=env)
 # The pinned upstream Makefile clears CI for this UI build. Warnings remain visible.
 run(['pnpm','run','build'],cwd=ui,env=dict(env,CI=''))
 run(['bash','scripts/compress_assets.sh'],cwd=s,env=env)
 assert (ui/'static/mantine-ui/index.html').is_file() and (ui/'static/react-app/index.html').is_file()
 (o/'bin').mkdir()
 ld='-X github.com/prometheus/common/version.Version=3.16.0-pointsman.1 -X github.com/prometheus/common/version.Revision='+pins['commit']+' -X github.com/prometheus/common/version.Branch=pointsman-security -X github.com/prometheus/common/version.BuildUser=pointsman -X github.com/prometheus/common/version.BuildDate=20261120'
 for name in ['prometheus','promtool']:
  run([str(o/'go/bin/go'),'build','-mod=readonly','-p','4','-trimpath','-tags','netgo,builtinassets','-ldflags',ld,'-o',str(o/'bin'/name),'./cmd/'+name],cwd=s,env=env)
  run([str(o/'go/bin/go'),'version','-m',str(o/'bin'/name)],env=env)
  actual=sha(o/'bin'/name);print(json.dumps({'binary':name,'actual_sha256':actual,'expected_sha256':pins['binaries'][name]}),flush=True)
  assert actual==pins['binaries'][name],(name,'does not match validated binary')
 assert all(sha(s/k)==v for k,v in locks.items()),'dependency lock changed'
 (o/'BUILD.json').write_text(json.dumps({'source_commit':pins['commit'],'binaries':pins['binaries'],'locks':locks},indent=2)+'\n')
if __name__=='__main__':main()
