#!/usr/bin/env python3
"""Reference capacity recipe over Pointsman's original loopback/accounting harness.

Prepare with a reviewed local binding. Execute only through run-pair.py. No public
provider target is accepted: the fixture uses WireMock on an dedicated Docker network.
The original verdicts and accounting judge remain authoritative.
"""
import argparse, collections, csv, datetime, hashlib, ipaddress, json, math, os, pathlib, re, shlex, signal, subprocess, sys, time, urllib.request

P = pathlib.Path
def sha(p):
    h=hashlib.sha256()
    with P(p).open('rb') as f:
        for b in iter(lambda:f.read(1024*1024),b''):h.update(b)
    return h.hexdigest()
def canon(o):return json.dumps(o,sort_keys=True,separators=(',',':'))
def hashed(o):return hashlib.sha256(canon(o).encode()).hexdigest()
def output(args):return subprocess.check_output(args,text=True).strip()
def write(p,o):P(p).write_text(json.dumps(o,indent=2)+'\n')
def rows(p):
    with P(p).open() as f:return list(csv.DictReader(f))
def check_hash(x):assert isinstance(x,str) and re.fullmatch('[a-f0-9]{64}',x);return x


def prepare(binding_file,out):
    b=json.loads(binding_file.read_text());root=P(b['sourceRoot']).resolve()
    assert root.is_dir() and not out.exists()
    assert b['reviewer'].strip() and b['maxSpend']==0
    for key in ('gatewayImage','policyImage'):assert re.fullmatch('sha256:[a-f0-9]{64}',b[key])
    for key in ('jarSha256','javaSha256'):check_hash(b[key])
    assert re.fullmatch('[0-9.+A-Za-z-]+',b['javaVersion'])
    assert re.fullmatch('[a-zA-Z0-9_.-]+',b['modelCacheVolume'])
    assert type(b['rate']) in (int,float) and math.isfinite(b['rate']) and .001<=b['rate']<=50 and type(b['measuredSeconds']) is int and 60<=b['measuredSeconds']<=900
    assert type(b.get('overloadMultiple')) is int and 1<=b['overloadMultiple']<=128 and b['rate']*b['overloadMultiple']<=160
    assert len(b['subnets'])==2
    for subnet in b['subnets']:assert ipaddress.ip_network(subnet).prefixlen==24 and ipaddress.ip_network(subnet).is_private
    assert b['subnets'][0]!=b['subnets'][1]
    settings={}
    for line in (root/'docker/docker-compose.qualified.yml').read_text().splitlines():
        if line.startswith('      ') and ': "' in line:
            k,v=line.strip().split(': ',1);settings[k]=json.loads(v)
    assert len(settings)==8
    # The supported reference recipe uses this explicit profile; proposals need separate readback/validation.
    assert settings['POINTSMAN_INTAKE_MAX_IN_FLIGHT']=='384'
    b['settings']=settings
    b['hostFingerprint']=sha('/etc/machine-id')
    cpu=P('/proc/cpuinfo').read_text();mem=P('/proc/meminfo').read_text()
    b['hostHardware']={'machine':os.uname().machine,'cpuModel':next((l.split(':',1)[1].strip() for l in cpu.splitlines() if l.startswith('model name')),'unknown'),'logicalCpus':os.cpu_count(),'memTotalKiB':int(next(l.split()[1] for l in mem.splitlines() if l.startswith('MemTotal:')))}
    assert isinstance(b['criteria'],dict) and b['criteria']['minDurationSeconds']==b['measuredSeconds']
    limits={'offeredTolerance':(0,.05),'syncP99Ms':(1,300000),'streamFirstTokenP99Ms':(1,300000),'streamCompletionP99Ms':(1,300000),'maxMemoryBytes':(1,10**13),'minDiskBytes':(5*1024**3,10**13),'maxQueueGrowthPerSecond':(0,.01),'headroomFraction':(.1,.5)}
    assert set(b['criteria'])==set(limits)|{'minDurationSeconds'}
    for key,(lo,hi) in limits.items(): assert type(b['criteria'][key]) in (int,float) and lo<=b['criteria'][key]<=hi,key
    assert b['minFreeBytes']>=b['criteria']['minDiskBytes']
    support=['pointsman-postgres:local','pointsman-redis-cache:local','pointsman-redis-counter:local','wiremock/wiremock:3.9.1','nginx:1.27-alpine']
    b['supportImages']={tag:output(['docker','image','inspect','--format','{{.Id}}',tag]) for tag in support}
    # Pin source helpers, configs and the prepared oracle. The latter must be built BEFORE traffic.
    inputs={}
    for directory in ('load-test','docker'):
        for p in sorted((root/directory).rglob('*')):
            if p.is_file() and not p.is_symlink() and '.git' not in p.parts:
                inputs[str(p.resolve())]=sha(p)
    cp=root/'load-test/target/reconciler-classpath.txt'
    assert cp.is_file() and (root/'load-test/target/classes').is_dir(),'prepare the existing offline reconciler first'
    for p in cp.read_text().strip().split(':'):
        assert P(p).is_file();inputs[str(P(p).resolve())]=sha(p)
    for rel in ('gateway/src/main/resources/application.yml','docker/docker-compose.qualified.yml'):
        inputs[str(root/rel)]=sha(root/rel)
    b['inputs']=inputs
    out.mkdir(mode=0o700,parents=True)
    source=(root/'load-test/run-loopback-ingress.sh').read_text();s=source;edits=[]
    def sub(old,new):
        nonlocal s
        assert s.count(old)==1,old[:100];s=s.replace(old,new);edits.append({'old':old,'new':new})
    sub("grep -E '^(POINTSMAN_|REDIS_COUNTER_HOST)'","grep -E '^(POINTSMAN_|REDIS_COUNTER_HOST|REDIS_COUNTER_COMMAND_TIMEOUT_MS=)'")
    sub('ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"','ROOT='+shlex.quote(str(root))+'; HERE="$ROOT/load-test"')
    sub('-f "$ROOT/docker/docker-compose.v1.yml" -f "$EVIDENCE/probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"',
        '-f "$ROOT/docker/docker-compose.v1.yml" -f "$EVIDENCE/probe.compose.yml" -f '+shlex.quote(str(out/'profile.json'))+' "${SUBNET_OVERLAY[@]}" "$@"')
    sub('compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1 || fail "stack did not start"',
        'compose create --no-build --pull never gateway wiremock > "$EVIDENCE/compose-create.log" 2>&1 || fail "stack create"\n'
        'MC_SRC="$(docker volume inspect --format \'{{.Mountpoint}}\' '+shlex.quote(b['modelCacheVolume'])+')"\n'
        'MC_DST="$(docker volume inspect --format \'{{.Mountpoint}}\' "${PROJECT}_model_cache")"\n'
        '[ -z "$(ls -A "$MC_DST")" ] || fail "owned model cache not empty"\n'
        'cp -a "$MC_SRC/." "$MC_DST/" || fail "model cache copy"\n'
        '[ "$(cd "$MC_SRC" && find . -type f -exec sha256sum {} + | sort -k2 | sha256sum)" = "$(cd "$MC_DST" && find . -type f -exec sha256sum {} + | sort -k2 | sha256sum)" ] || fail "model cache differs"\n'
        'compose up --detach --no-build --pull never gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1 || fail "stack did not start"')
    sub('''check config.max_in_flight_not_overridden "" "$(envv POINTSMAN_INTAKE_MAX_IN_FLIGHT)"
check config.max_in_flight_shipped_default "$MAX_IN_FLIGHT" "$(awk '/^  intake:/{i=1;next} i && /max-in-flight:/{print $2; exit}' "$ROOT/gateway/src/main/resources/application.yml")"''',
        'check capacity.intake "$MAX_IN_FLIGHT" "$(envv POINTSMAN_INTAKE_MAX_IN_FLIGHT)"\n'+
        'check capacity.image '+shlex.quote(b['gatewayImage'])+' "$(docker inspect --format \'{{.Image}}\' "$GATEWAY_ID")"\n'+
        'check capacity.jar '+b['jarSha256']+' "$(docker exec "$GATEWAY_ID" sha256sum /app/app.jar | cut -d\' \' -f1)"\n'+
        'check capacity.java_binary '+b['javaSha256']+' "$(docker exec "$GATEWAY_ID" sha256sum /proc/1/exe | cut -d\' \' -f1)"\n'+
        'docker logs "$GATEWAY_ID" > "$EVIDENCE/startup.log" 2>&1\n'+
        'check capacity.base64 false "$(awk \'$2 == "UseBASE64Intrinsics" {print $4}\' "$EVIDENCE/startup.log")"\n'+
        'check capacity.java_version '+shlex.quote(b['javaVersion'])+' "$(awk \'/Starting GatewayApplication .* using Java/{for(i=1;i<=NF;i++)if($i=="Java"){print $(i+1);exit}}\' "$EVIDENCE/startup.log")"\n'+
        ''.join('check capacity.setting.'+k+' '+shlex.quote(v)+' "$(envv '+k+')"\n' for k,v in sorted(settings.items())))
    sub('python3 "$HERE/ingress-generator.py"','python3 '+shlex.quote(str(out/'generator.py')))
    sub('docker run -d --name "$NGINX_NAME"','docker run --pull=never --label "pointsman.capacity.project=$PROJECT" -d --name "$NGINX_NAME"')
    sub('step FIXTURE_CONTROL',
        'NET_ID="$(docker inspect -f \'{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}\' "$GATEWAY_ID")"\n'
        'check capacity.fixture_bridge false "$(docker network inspect --format \'{{.Internal}}\' "$NET_ID")"\n'
        'check capacity.network_owner "$PROJECT" "$(docker network inspect --format \'{{index .Labels "com.docker.compose.project"}}\' "$NET_ID")"\n'
        'docker inspect "$GATEWAY_ID" > "$EVIDENCE/gateway-identity.json"\n'
        '[ "$FAILED" -eq 0 ] || fail "pre-traffic binding or configuration failed"\nstep FIXTURE_CONTROL')
    (out/'harness.sh').write_text(s);subprocess.run(['bash','-n',str(out/'harness.sh')],check=True)
    generator=(root/'load-test/ingress-generator.py').read_text()
    anchor='                out["chunks"] += 1\n                event = json.loads(data)\n'
    assert generator.count(anchor)==1
    generator=generator.replace(anchor,anchor+'''                if any(isinstance(c.get("delta", {}).get("content"), str) and c["delta"]["content"] for c in event.get("choices", []) if isinstance(c, dict)):
                    dt = int((time.time() - started) * 1000) + lag_ms
                    out["diagnostic"].setdefault("first_content_ms", dt)
                    out["diagnostic"]["last_content_ms"] = dt
                    out["diagnostic"]["content_chunks"] = out["diagnostic"].get("content_chunks", 0) + 1
''')
    (out/'generator.py').write_text(generator);compile(generator,str(out/'generator.py'),'exec')
    # The generator executes its sibling judge. Ship and pin that transitive tool.
    (out/'ingress-verdict.py').write_bytes((root/'load-test/ingress-verdict.py').read_bytes())
    support_services={service:{'image':b['supportImages'][tag],'pull_policy':'never'} for service,tag in {'postgres':'pointsman-postgres:local','redis-stack':'pointsman-redis-cache:local','redis-counter':'pointsman-redis-counter:local','wiremock':'wiremock/wiremock:3.9.1'}.items()}
    write(out/'profile.json',{'services':{**support_services,'gateway':{'image':b['gatewayImage'],'pull_policy':'never','environment':{**settings,'JDK_JAVA_OPTIONS':'-XX:+PrintFlagsFinal'}},'policy-service':{'image':b['policyImage'],'pull_policy':'never'}},'networks':{'default':{'internal':False}}})
    (out/'loopback.py').write_bytes(P(__file__).read_bytes())
    for mode in ('runner','verifier','stopper'):
        (out/(mode+'.py')).write_text('from loopback import entry\nentry('+repr(mode)+')\n')
    write(out/'BINDING.json',b);write(out/'DERIVATION.json',{'source_sha256':hashlib.sha256(source.encode()).hexdigest(),'edits':edits,'generator_change':'diagnostic content timing only; original CSVs and judge unchanged'})
    plan={'schema':'pointsman.capacity-recipe/v1','scope':'isolated-simulated-single-gateway','maxSpend':0,'reviewed':True,'reviewer':b['reviewer'],'repetitions':2,'wallSeconds':2400,'stopSeconds':120,'minFreeBytes':b['minFreeBytes'],'maxLogBytes':64*1024**2,'lock':b['lock'],'runner':'runner.py','verifier':'verifier.py','stopper':'stopper.py','files':{p.name:sha(p) for p in out.iterdir() if p.is_file()}}
    write(out/'PLAN.json',plan)


def inputs(b):
    for path,digest in b['inputs'].items():assert sha(path)==digest,'source/oracle changed: '+path
    for tag,digest in b['supportImages'].items():assert output(['docker','image','inspect','--format','{{.Id}}',tag])==digest,'support image changed: '+tag
    for key in ('gatewayImage','policyImage'):assert output(['docker','image','inspect','--format','{{.Id}}',b[key]])==b[key]


def stop(project,d):
    # The harness can remove its TLS container in its own exit trap. Treat that
    # observed disappearance as stopped, while refusing ownership drift.
    ids=sorted(set(output(['docker','ps','-aq','--no-trunc','--filter','label=com.docker.compose.project='+project]).split()+output(['docker','ps','-aq','--no-trunc','--filter','label=pointsman.capacity.project='+project]).split()))
    records=[];absent=[];stop_exits={}
    def inspect(cid):
        current=output(['docker','ps','-aq','--no-trunc']).split()
        if cid not in current:return None
        r=subprocess.run(['docker','inspect',cid],capture_output=True,text=True)
        if r.returncode:
            assert cid not in output(['docker','ps','-aq','--no-trunc']).split(),'inspect failed for existing container'
            return None
        info=json.loads(r.stdout)[0]
        assert info['Config']['Labels'].get('com.docker.compose.project')==project or info['Config']['Labels'].get('pointsman.capacity.project')==project,'stop ownership drift'
        return info
    for cid in ids:
        r=inspect(cid)
        if r is None:absent.append(cid);continue
        records.append(r)
        with (d/(r['Id']+'.log')).open('w') as f:subprocess.run(['docker','logs',r['Id']],stdout=f,stderr=subprocess.STDOUT)
        if r['State']['Paused']:subprocess.run(['docker','unpause',r['Id']],check=True)
        stop_exits[cid]=subprocess.run(['docker','stop','-t','30',cid]).returncode
        after=inspect(cid)
        if after is None:absent.append(cid)
        else:assert not after['State']['Running'] and not after['State']['Paused'],'owned container still active'
    write(d/'retained-identities.json',records)
    assert not output(['docker','ps','-q','--filter','label=com.docker.compose.project='+project])
    assert not output(['docker','ps','-q','--filter','label=pointsman.capacity.project='+project])
    write(d/'STOPPED.json',{'project':project,'containers_stopped':True,'volumes_retained_by_stopper':True,'already_absent':absent,'stop_exits':stop_exits})


def ports_for(n):
    assert n in (1,2)
    # Disjoint loopback bindings avoid the previous fixture's socket teardown.
    return {k:v+100*(n-1) for k,v in {'GATEWAY':28088,'POSTGRES':25441,'REDIS':26387,'WIREMOCK':28095,'TLS':28443}.items()}


def run(b,base,d,n,project):
    inputs(b);assert not output(['docker','ps','-q']),'rig must be idle'
    assert not output(['docker','ps','-aq','--filter','label=com.docker.compose.project='+project])
    subnet=ipaddress.ip_network(b['subnets'][n-1])
    networks=json.loads(output(['docker','network','inspect',*output(['docker','network','ls','-q']).split()]))
    for net in networks:
        for cfg in net.get('IPAM',{}).get('Config') or []:
            if cfg.get('Subnet'):
                other=ipaddress.ip_network(cfg['Subnet'],strict=False)
                assert other.version!=subnet.version or not other.overlaps(subnet),'subnet overlaps retained network'
    for route in json.loads(output(['ip','-j','route','show'])):
        dest=route.get('dst','default')
        if dest!='default':
            other=ipaddress.ip_network(dest,strict=False)
            assert other.version!=subnet.version or not other.overlaps(subnet),'subnet overlaps host route'
    import socket
    ports=ports_for(n)
    for port in ports.values():
        with socket.socket() as sock: sock.bind(('127.0.0.1',port))
    env=os.environ.copy();env.update(EVIDENCE=str(d/'evidence'),PROBE_PROJECT=project,PROBE_RATE=str(b['rate']),PROBE_MEASURED_S=str(b['measuredSeconds']),PROBE_EXPECTED_MAX_IN_FLIGHT='384',PROBE_OVERLOAD_MULTIPLE=str(b['overloadMultiple']),PROBE_SUBNET=str(subnet))
    env.update({f'PROBE_{key}_PORT':str(port) for key,port in ports.items()})
    start=time.time();write(d/'START.json',{'epoch':start,'project':project,'repetition':n})
    p=subprocess.Popen(['bash',str(base/'harness.sh')],env=env)
    try:
        with (d/'resources.jsonl').open('w') as f:
            while p.poll() is None:
                status=d/'evidence/status'
                if status.exists() and 'TRAFFIC ' in status.read_text() and not (d/'evidence/sampler.stop').exists():
                    sample={'at':time.time(),'freeBytes':os.statvfs(d).f_bavail*os.statvfs(d).f_frsize}
                    try:
                        ids=output(['docker','ps','-q','--filter','label=com.docker.compose.project='+project,'--filter','label=com.docker.compose.service=gateway']).split();assert len(ids)==1
                        pid=int(output(['docker','inspect','--format','{{.State.Pid}}',ids[0]]))
                        cgroup=next(x[3:] for x in P(f'/proc/{pid}/cgroup').read_text().splitlines() if x.startswith('0::'))
                        cg=(P('/sys/fs/cgroup')/cgroup.lstrip('/')).resolve();assert cg.is_relative_to('/sys/fs/cgroup')
                        sample['memoryBytes']=int((cg/'memory.current').read_text())
                        with urllib.request.urlopen(f'http://127.0.0.1:{ports["GATEWAY"]}/actuator/prometheus',timeout=2) as response:metrics=response.read(8*1024*1024).decode()
                        key='gateway_usage_journal_io_queued'; found=[float(x.split()[-1]) for x in metrics.splitlines() if x.startswith(key+' ') or x.startswith(key+'{')];assert len(found)==1
                        sample['queue']=found[0]
                    except Exception as e:sample['error']=type(e).__name__
                    f.write(json.dumps(sample)+'\n');f.flush()
                time.sleep(2)
        rc=p.wait();write(d/'END.json',{'epoch':time.time(),'exit':rc});assert rc==0,'harness failed'
        inputs(b)
        write(d/'SEAL.json',{str(p.relative_to(d/'evidence')):sha(p) for p in sorted((d/'evidence').rglob('*')) if p.is_file()})
    finally:
        if p.poll() is None:p.terminate();p.wait(timeout=120)


def verify(b,base,d,n,result):
    inputs(b)
    ev=d/'evidence';seal=json.loads((d/'SEAL.json').read_text());checks={}
    checks['seal']=set(seal)=={str(p.relative_to(ev)) for p in ev.rglob('*') if p.is_file()} and all(sha(ev/k)==v for k,v in seal.items())
    lines=(ev/'verdicts.tsv').read_text().splitlines()
    checks['original_gates']=len(lines)>30 and not any(x.startswith('FAIL\t') for x in lines) and any(x.startswith('PASS\taccounting.ingress_judge_pass\t') for x in lines)
    checks['terminal']=bool(re.search(r'^TERMINAL PASS rc=0 ',(ev/'status').read_text(),re.M))
    judge_out=result.with_suffix('.judge.json')
    rc=subprocess.run([sys.executable,str(P(b['sourceRoot'])/'load-test/ingress-judge.py'),str(ev/'accounting/observations.json'),str(judge_out)],stdout=subprocess.DEVNULL).returncode
    checks['accounting_judge_recomputed']=rc==0
    ds=rows(ev/'accounting/capture/provider_dispatches.csv');checks['zero_unknown']=len(ds)>0 and all(r['outcome']!='UNKNOWN' for r in ds)
    receipts=json.loads((ev/'accounting/capture/provider-receipts.json').read_text())
    receipt_ids=[]
    for row in receipts.get('requests',[]):
        hs={k.lower():v for k,v in row.get('request',{}).get('headers',{}).items()}
        v=hs.get('x-pointsman-dispatch-id');receipt_ids.append(v[0] if isinstance(v,list) and len(v)==1 else v)
    checks['every_dispatch_receipted']=bool(ds) and receipts.get('requestJournalDisabled') is False and collections.Counter(receipt_ids)==collections.Counter(r['dispatch_id'] for r in ds) and len(set(receipt_ids))==len(receipt_ids)
    reservations=rows(ev/'accounting/capture/counter_reservation.csv')
    checks['terminal_reservations']=bool(reservations) and all(r['state'] in ('SETTLED','REFUSED','RELEASED') for r in reservations)
    checks['journal_drained']=any(x=='PASS\taccounting.journal_drained\texpected=0\tactual=0' for x in lines)
    counter=[x.split('\t') for x in lines if x.startswith('PASS\taccounting.counter_equals_ledger\t')]
    checks['counter_ledger_agree']=len(counter)==1 and counter[0][2].split('=',1)[1]==counter[0][3].split('=',1)[1]
    phases=rows(ev/'gen/ingress-phases.csv');measure=[r for r in phases if r['phase']=='measured']
    diagnostics={r['client_request_id']:r for r in map(json.loads,(ev/'gen/ingress-diagnostics.jsonl').read_text().splitlines())}
    outcomes={r['client_request_id']:r for r in rows(ev/'gen/client-outcomes.csv')}
    streams=[r for r in measure if r['cohort'] in ('sse','ssl')]
    sync=[r for r in measure if r['cohort'] not in ('sse','ssl','ssc','syc')]
    cancels=[r for r in measure if r['cohort'] in ('ssc','syc')]
    checks['mixed_cohorts']=bool(streams and sync and cancels)
    checks['incremental_streams']=bool(streams) and all(diagnostics[r['client_request_id']].get('content_chunks',0)>=2 and diagnostics[r['client_request_id']].get('last_content_ms',0)>diagnostics[r['client_request_id']].get('first_content_ms',0) and outcomes[r['client_request_id']]['stream_done']=='yes' for r in streams)
    checks['normal_success']=bool(measure) and all(r['http_status']=='200' for r in sync+streams) and all(r['http_status']=='200' or r['error_code']=='client_abort' for r in cancels)
    samples=list(map(json.loads,(d/'resources.jsonl').read_text().splitlines()))
    lo=min(int(r['started_at_ms']) for r in measure)/1000;hi=lo+b['measuredSeconds']
    measured_samples=[r for r in samples if lo<=r['at']<=hi]
    checks['resource_coverage']=len(measured_samples)>=b['measuredSeconds']//3 and all('error' not in r for r in measured_samples)
    checks['resource_sample_gap']=bool(measured_samples) and all(c['at']-a['at']<=6 for a,c in zip(measured_samples,measured_samples[1:]))
    occ=json.loads((ev/'occupancy.json').read_text());checks['bounded_overload_recovery']=occ['overload']['max_in_flight']<=384 and occ['overload']['shed_delta']>0 and occ['recovery']['shed_delta']==0
    def p99(values):return sorted(values)[math.ceil(len(values)*.99)-1]
    metrics={'syncP99Ms':p99([int(r['latency_ms'])+int(r['lag_ms']) for r in sync]),'streamFirstTokenP99Ms':p99([diagnostics[r['client_request_id']]['first_content_ms'] for r in streams]),'streamCompletionP99Ms':p99([int(r['latency_ms'])+int(r['lag_ms']) for r in streams])}
    if checks['resource_coverage']:
        metrics.update(peakMemoryBytes=max(r['memoryBytes'] for r in measured_samples),minimumDiskBytes=min(r['freeBytes'] for r in measured_samples),queueGrowthPerSecond=(sum(r['queue'] for r in measured_samples[-10:])/len(measured_samples[-10:])-sum(r['queue'] for r in measured_samples[:10])/len(measured_samples[:10]))/max(1,b['measuredSeconds']-20))
    checks['resource_limits']=checks['resource_coverage'] and metrics['peakMemoryBytes']<=b['criteria']['maxMemoryBytes'] and metrics['minimumDiskBytes']>=b['criteria']['minDiskBytes'] and metrics['queueGrowthPerSecond']<=b['criteria']['maxQueueGrowthPerSecond']
    checks['latency_limits']=all(metrics[k]<=b['criteria'][k] for k in ('syncP99Ms','streamFirstTokenP99Ms','streamCompletionP99Ms'))
    report={'pass':all(checks.values()),'checks':checks,'metrics':metrics,'normal_requests':len(measure),'dispatches_all_phases':len(ds),'scope':'bounded same-host synthetic fixture, not endurance or maximum RPS'}
    write(result,report);assert report['pass'],report


def assemble(recipe,pair,out):
    """Produce the interchange file from independently checked raw fixture outputs."""
    b=json.loads((recipe/'BINDING.json').read_text());final=json.loads((pair/'RESULT.json').read_text());assert final['pass'] is True
    binding={'image':b['gatewayImage'].split(':')[1],'settings':hashed(b['settings']),
             'workload':hashed({'fixture':'loopback-seven-cohort','providerMs':5000,'source_generator':sha(recipe/'generator.py')}),
             'hardware':'','runner':hashed({'recipe':sha(recipe/'loopback.py'),'source_inputs':b['inputs'],'support_images':b['supportImages'],'policy_image':b['policyImage'],'controller':json.loads((pair/'START.json').read_text())['controller_sha256']}),'criteria':hashed(b['criteria'])}
    runs=[];hardware_hashes=[]
    for n in (1,2):
        d=pair/f'pass-{n}';ev=d/'evidence';a=json.loads((d/'verify-1.json').read_text());z=json.loads((d/'verify-2.json').read_text());assert a==z and a['pass']
        identity=json.loads((ev/'gateway-identity.json').read_text())[0]
        allocation={k:identity['HostConfig'][k] for k in ('Memory','NanoCpus','CpuQuota','CpuPeriod','CpusetCpus')}
        hardware_hashes.append(hashed({'host':b['hostFingerprint'],'hardware':b['hostHardware'],'allocation':allocation}));binding['hardware']=hardware_hashes[-1]
        p=[r for r in rows(ev/'gen/ingress-phases.csv') if r['phase']=='measured']
        gen=json.loads((ev/'gen/ingress-summary.json').read_text());assert gen['generator_errors']=={}
        cancelled=[r for r in p if r['cohort'] in ('ssc','syc')]
        sync=[r for r in p if r['cohort'] not in ('ssc','syc','sse','ssl')];streams=[r for r in p if r['cohort'] in ('sse','ssl')]
        start=json.loads((d/'START.json').read_text())['epoch'];end=json.loads((d/'END.json').read_text())['epoch']
        stamp=lambda epoch:datetime.datetime.fromtimestamp(epoch,datetime.timezone.utc).isoformat(timespec='milliseconds').replace('+00:00','Z')
        run={'id':f'pass-{n}','repetition':n,'rate':b['rate'],'startedAt':stamp(start),'endedAt':stamp(end),'binding':dict(binding),'durationSeconds':b['measuredSeconds'],
             'offered':len(p),'completed':len(sync)+len(streams),'refused':sum(r['http_status']!='200' and r['error_code']!='client_abort' for r in p),'clientErrors':0,'generatorMissed':gen['generator_saturation'],
             'syncRequests':len(sync),'streamRequests':len(streams),'cancellations':len(cancelled),'matchedCancellations':len(cancelled),
             'providerAttempts':a['dispatches_all_phases'],'providerReceipts':a['dispatches_all_phases'],'unknown':0,'violations':0,'unexplained':0,'chargeDifferenceMicros':0,'openReservations':0,'journalPending':0,
             'incrementalStreams':a['checks']['incremental_streams'],'recoveryPassed':a['checks']['bounded_overload_recovery'],'overloadBounded':a['checks']['bounded_overload_recovery'],'recoveryEvidenceHash':sha(ev/'occupancy.json'),**a['metrics']}
        files=[{'path':str(p.relative_to(d)),'bytes':p.stat().st_size,'sha256':sha(p)} for p in sorted(d.rglob('*')) if p.is_file() and p.name!='MANIFEST.json']
        manifest=d/'MANIFEST.json';assert not manifest.exists();write(manifest,{'run':run,'criteria':b['criteria'],'files':files})
        runs.append({**run,'evidenceHash':sha(manifest)})
    assert len(set(hardware_hashes))==1,'hardware allocation differs between repetitions'
    measurement={'schemaVersion':1,'kind':'pointsman-capacity-measurement','scope':'isolated-simulated-single-gateway','binding':binding,'criteria':b['criteria'],'runs':runs}
    assert not out.exists();write(out,measurement)


def entry(mode):
    a=argparse.ArgumentParser();a.add_argument('--plan');a.add_argument('--out',type=P);a.add_argument('--repetition',type=int);a.add_argument('--project');a.add_argument('--result',type=P);args=a.parse_args()
    assert re.fullmatch(r'pm-cap-[a-f0-9]{12}-[12]',args.project)
    base=P(__file__).resolve().parent;b=json.loads((base/'BINDING.json').read_text())
    if mode=='runner':run(b,base,args.out,args.repetition,args.project)
    elif mode=='verifier':verify(b,base,args.out,args.repetition,args.result)
    else:stop(args.project,args.out)


if __name__=='__main__':
    a=argparse.ArgumentParser(description=__doc__);a.add_argument('--binding',type=P);a.add_argument('--out',type=P,required=True);a.add_argument('--assemble',type=P);a.add_argument('--recipe',type=P);args=a.parse_args()
    if args.assemble:
        assert args.recipe and not args.binding;assemble(args.recipe.resolve(),args.assemble.resolve(),args.out.resolve())
    else:
        assert args.binding and not args.recipe;prepare(args.binding.resolve(),args.out.resolve())
