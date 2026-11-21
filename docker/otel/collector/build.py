import pathlib,json,hashlib,os,subprocess,sys,tarfile,shutil,platform
from validate_pins import validate
R=pathlib.Path(__file__).resolve().parent
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def run(a,**kw):subprocess.run(a,check=True,**kw)
def fetch(url,p,expected):
 run(['curl','--fail','--location','--silent','--show-error','--max-time','300',url,'-o',str(p)]);assert sha(p)==expected,(p,'checksum')
def unpack(a,p):
 p.mkdir(parents=True)
 with tarfile.open(a) as t:
  for m in t:
   q=pathlib.PurePosixPath(m.name);assert not q.is_absolute() and '..' not in q.parts
   m.name=str(pathlib.PurePosixPath(*q.parts[1:]))
   if m.name!='.':t.extract(m,p,filter='data')
def main():
 assert platform.system()=='Linux' and platform.machine()=='x86_64'
 o=pathlib.Path(sys.argv[1]).resolve();o.mkdir();pins=validate(json.loads((R/'pins.json').read_text()))
 fetch('https://go.dev/dl/go'+pins['go_version']+'.linux-amd64.tar.gz',o/'go.tar.gz',pins['go_sdk_sha256']);unpack(o/'go.tar.gz',o/'go')
 env=os.environ.copy();env.update(HOME=str(o),USER='root',SHELL='/bin/bash',PATH=str(o/'go/bin')+':/usr/bin:/bin',GOTOOLCHAIN='local',GOMAXPROCS='4',CGO_ENABLED='0',GOOS='linux',GOARCH='amd64',GOCACHE=os.environ.get('POINTSMAN_GO_CACHE',str(o/'gocache')),GOMODCACHE=os.environ.get('POINTSMAN_GO_MODULES',str(o/'modules')),GOPATH=str(o/'gopath'),GOTMPDIR=str(o/'tmp'),GIT_CONFIG_NOSYSTEM='1',GIT_CONFIG_GLOBAL='/dev/null')
 (o/'tmp').mkdir();(o/'bin').mkdir()
 fetch('https://codeload.github.com/open-telemetry/opentelemetry-collector-releases/tar.gz/'+pins['source_commit'],o/'source.tar.gz',pins['source_sha256']);unpack(o/'source.tar.gz',o/'source')
 fetch('https://github.com/open-telemetry/opentelemetry-ebpf-instrumentation/releases/download/'+pins['obi_version']+'/'+pins['obi_filename'],o/'obi.tar.gz',pins['obi_sha256']);unpack(o/'obi.tar.gz',o/'source/internal/obi-src')
 run(['go','install',pins['builder_module']],env=env)
 run(['bash','scripts/build.sh','-d','otelcol-contrib','-s','true','-b',str(o/'gopath/bin/builder')],cwd=o/'source',env=env)
 src=o/'source/distributions/otelcol-contrib/_build';assert sha(src/'components.go')==pins['components_sha256'],'component generation drift'
 for name in ['go.mod','go.sum']:shutil.copy2(R/name,src/name)
 locks={name:sha(src/name) for name in ['go.mod','go.sum']}
 binary=o/'bin/otelcol-contrib'
 run(['go','build','-mod=readonly','-trimpath','-tags','grpcnotrace','-ldflags','-s -w','-o',str(binary),'.'],cwd=src,env=env)
 assert sha(binary)==pins['binary_sha256'],'binary differs from validated artifact'
 assert all(sha(src/k)==v for k,v in locks.items()),'lock drift'
 run(['go','version','-m',str(binary)],env=env)
 (o/'BUILD.json').write_text(json.dumps({'binary':sha(binary),'locks':locks,'pins':pins},indent=2)+'\n')
if __name__=='__main__':main()
