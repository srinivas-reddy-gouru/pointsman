import pathlib,json,hashlib,subprocess,tarfile,shutil,os,sys,platform
R=pathlib.Path(__file__).resolve().parent

def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def run(a,**kw):subprocess.run(a,check=True,**kw)
def download(url,p,expected):
 run(['curl','--fail','--location','--silent','--show-error','--max-time','300',url,'-o',str(p)]);assert sha(p)==expected,'download identity'
def unpack(p,d):
 d.mkdir()
 with tarfile.open(p) as t:
  for m in t:
   q=pathlib.PurePosixPath(m.name);assert not q.is_absolute() and '..' not in q.parts
   m.name=str(pathlib.PurePosixPath(*q.parts[1:]))
   if m.name!='.':t.extract(m,d,filter='data')
def main():
 assert platform.system()=='Linux' and platform.machine()=='x86_64'
 p=json.loads((R/'pins.json').read_text());locks=json.loads((R/'locks.json').read_text())
 assert len(locks)==104 and all(sha(R/'locks'/k)==v for k,v in locks.items())
 o=pathlib.Path(sys.argv[1]).resolve();o.mkdir();download('https://go.dev/dl/go'+p['go_version']+'.linux-amd64.tar.gz',o/'go.tar.gz',p['go_sdk_sha256']);unpack(o/'go.tar.gz',o/'go')
 download('https://codeload.github.com/grafana/grafana/tar.gz/'+p['commit'],o/'source.tar.gz',p['source_sha256']);unpack(o/'source.tar.gz',o/'source');s=o/'source'
 for k in locks:
  dest=s/k;assert dest.exists(),'workspace lock must exist upstream';shutil.copy2(R/'locks'/k,dest)
 for x in ['tmp','bin']: (o/x).mkdir()
 env=os.environ.copy();env.update(HOME=str(o),USER='root',SHELL='/bin/bash',PATH=str(o/'go/bin')+':/usr/bin:/bin',GOTOOLCHAIN='local',GOMAXPROCS='4',CGO_ENABLED='0',GOOS='linux',GOARCH='amd64',GOCACHE=str(o/'gocache'),GOMODCACHE=str(o/'modules'),GOPATH=str(o/'gopath'),GOTMPDIR=str(o/'tmp'),GOFLAGS='-mod=readonly -p=4',GIT_CONFIG_NOSYSTEM='1',GIT_CONFIG_GLOBAL='/dev/null')
 run(['make','build-go','GO_BUILD_TAGS=oss','WIRE_TAGS=oss','COMMIT_SHA='+p['commit'],'BUILD_BRANCH=pointsman-security','SOURCE_DATE_EPOCH=1795132800'],cwd=s,env=env)
 binary=s/'bin/linux/amd64/grafana';assert sha(binary)==p['binary_sha256'],'binary differs from validated artifact';assert all(sha(s/k)==v for k,v in locks.items()),'workspace lock drift';shutil.copy2(binary,o/'bin/grafana')
 (o/'BUILD.json').write_text(json.dumps({'binary':sha(binary),'workspace_locks':locks,'pins':p},indent=2)+'\n')
if __name__=='__main__':main()
