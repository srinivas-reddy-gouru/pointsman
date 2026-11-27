#!/usr/bin/env python3
"""Render a two-replica deployment from an already resolved/pinned v1 Compose file.

Does not launch, discover credentials, choose capacity or modify existing files.
The output contains the input's secrets: files0600, directory0700, never stdout.
"""
import argparse,copy,hashlib,json,os,re
from pathlib import Path
STANDARD_PROMETHEUS_SHA256='a11a59f1890f056fb0f7d86254d2a66a9bf139d42c3cd4d2833dbf3a82810e66'
PIN=re.compile(r'(?:sha256:|.+@sha256:)[a-f0-9]{64}\Z')
REQUIRED={
 'POINTSMAN_BUDGET_FAILURE_MODE':'deny',
 'POINTSMAN_BUDGET_FENCE_STORE_CHECKS':'enforce',
 'POINTSMAN_BUDGET_MANIFEST_ENABLED':'true',
 'POINTSMAN_BUDGET_RECONCILE_APPLY_ENABLED':'true',
 'POINTSMAN_BUDGET_RECONCILE_TRANSACTION_FIRST':'true',
 'POINTSMAN_USAGE_JOURNAL_REQUIRE_VOLUME':'true',
}
def proxy_config(names,diagnostic=False):
    assert len(names)==2 and all(re.fullmatch(r'[a-z][a-z0-9-]{0,40}',n) for n in names)
    servers=''.join('  server '+n+' '+n+':8080 check inter 1s fall 2 rise 2 resolvers docker resolve-prefer ipv4 init-addr libc,none\n' for n in names)
    check='  option httpchk GET /actuator/health/readiness\n  http-check expect status 200\n'
    diag='  http-response set-header X-Test-Upstream %[srv_name]\n' if diagnostic else ''
    return """global
  maxconn 1024
  nbthread 2
  log stdout format raw local0 warning
defaults
  mode http
  log global
  timeout connect 2s
  timeout check 2s
  timeout client 300s
  timeout server 300s
  timeout http-request 10s
  timeout http-keep-alive 10s
  retries 0
  no option redispatch
resolvers docker
  nameserver embedded 127.0.0.11:53
  resolve_retries 3
  timeout resolve 1s
  timeout retry 1s
  hold valid 5s
  hold obsolete 5s
frontend ingress
  bind :8080
  acl admin_path path_beg /admin/
  use_backend controlplane if admin_path
  default_backend dataplane
backend dataplane
  balance roundrobin
"""+check+diag+servers+"""backend controlplane
  balance source
  hash-type consistent
"""+check+diag+servers

def monitoring_config():
    # JSON is valid YAML; no external parser or credential serialization needed.
    return {'global':{'scrape_interval':'15s','evaluation_interval':'15s'},
      'rule_files':['/etc/prometheus/alert-rules.yml'],
      'scrape_configs':[{'job_name':'gateway','metrics_path':'/actuator/prometheus',
        'authorization':{'type':'Bearer','credentials_file':'/tmp/pointsman-metrics-token'},
        'static_configs':[{'targets':['gateway-a:8080'],'labels':{'gateway_replica':'a'}},
                          {'targets':['gateway-b:8080'],'labels':{'gateway_replica':'b'}}]},
        {'job_name':'policy-service','metrics_path':'/metrics','static_configs':[{'targets':['policy-service:8081']}]}]}
def render(doc,out,proxy_image,port=8080,prometheus_config=None):
    d=copy.deepcopy(doc);services=d['services'];original=services.pop('gateway')
    assert PIN.fullmatch(original.get('image','')),'pin gateway image by digest'
    assert PIN.fullmatch(proxy_image),'pin proxy image by digest'
    assert all(PIN.fullmatch(v.get('image','')) and not v.get('build') for v in services.values()),'pin every dependency image and remove build directives first'
    env=original.get('environment',{})
    assert all(str(env.get(k,'')).lower()==v for k,v in REQUIRED.items()),'durable fail-closed v1 profile required'
    assert all(env.get(k) for k in ['POINTSMAN_AUTH_PEPPER','POSTGRES_HOST','REDIS_COUNTER_HOST','REDIS_CACHE_HOST']),'shared identity/database/counter/cache configuration required'
    assert not any(original.get(k) for k in ['entrypoint','command','privileged']) and original.get('pid')!='host','runtime/privilege overrides require review'
    assert not any(env.get(k) for k in ['JDK_JAVA_OPTIONS','_JAVA_OPTIONS','JAVA_OPTS','CLASSPATH','LD_PRELOAD','LD_LIBRARY_PATH']),'runtime environment override requires review'
    assert set((env.get('JAVA_TOOL_OPTIONS') or '').split()) <= {'-XX:-UseBASE64Intrinsics','-XX:+PrintFlagsFinal'},'review custom JVM options separately'
    assert not any(env.get(k) for k in ['SPRING_CONFIG_LOCATION','SPRING_CONFIG_ADDITIONAL_LOCATION','SPRING_CONFIG_IMPORT']),'external property source requires review'
    if env.get('SPRING_APPLICATION_JSON'):
        extra=json.loads(env['SPRING_APPLICATION_JSON'])
        assert set(extra)<= {'pointsman','resilience4j'} and set(extra.get('pointsman',{}))<= {'routing'},'higher-precedence profile override requires review'
    mounts=original.get('volumes',[])
    assert len(mounts)==2,'additional gateway mounts require review'
    for v in mounts:
        target=Path(v['target'])
        assert not any(target==x or target in x.parents or x in target.parents for x in [Path('/app/app.jar'),Path('/opt/java/openjdk')]),'runtime mount override refused'
    journal=[v for v in mounts if v.get('target')=='/data/usage']
    cache=[v for v in mounts if v.get('target')=='/home/pointsman/.djl.ai']
    assert len(journal)==len(cache)==1 and all(v['type']=='volume' and not v.get('read_only',False) for v in journal+cache),'named private journal/cache required'
    assert not original.get('network_mode'),'host networking is not supported'
    names=['gateway-a','gateway-b'];volumes=d.setdefault('volumes',{})
    for name in names:
        g=copy.deepcopy(original)
        for k in ['ports','container_name','hostname','build','profiles']:g.pop(k,None)
        for net in g.get('networks',{}).values():
            if isinstance(net,dict):net.pop('aliases',None)
        g['user']='pointsman';g['cap_drop']=['ALL'];g['security_opt']=['no-new-privileges:true'];g['read_only']=True
        g['stop_grace_period']='40s'
        g['tmpfs']=['/tmp:rw,nosuid,nodev,noexec,size=268435456','/run/pointsman-native:rw,exec,nosuid,nodev,mode=1777,size=268435456']
        e=g['environment'];e['DJL_CACHE_DIR']='/home/pointsman/.djl.ai'
        opts=e.get('JAVA_TOOL_OPTIONS') or '';assert '-Djava.io.tmpdir=' not in opts,'review existing native scratch override first'
        e['JAVA_TOOL_OPTIONS']=(opts+' -Djava.io.tmpdir=/run/pointsman-native').strip()
        for m in g['volumes']:
            if m['target'] in ['/data/usage','/home/pointsman/.djl.ai']:
                m['source']=name+('-journal' if m['target']=='/data/usage' else '-native-cache')
                volumes[m['source']]={}
        services[name]=g
    services['gateway']={
        'image':proxy_image,'entrypoint':['haproxy','-W','-db','-f','/usr/local/etc/haproxy/pointsman.cfg'],
        'mem_limit':268435456,'cpus':1.0,'user':'65532:65532','read_only':True,'cap_drop':['ALL'],'security_opt':['no-new-privileges:true'],
        'tmpfs':['/tmp:rw,nosuid,nodev,noexec,size=67108864'],
        'volumes':[{'type':'bind','source':str(out/'haproxy.cfg'),'target':'/usr/local/etc/haproxy/pointsman.cfg','read_only':True}],
        'ports':[{'target':8080,'published':str(port),'host_ip':'127.0.0.1','protocol':'tcp'}],
        'networks':copy.deepcopy(original.get('networks',{'default':None})),
        'depends_on':{name:{'condition':'service_healthy'} for name in names},
        'restart':original.get('restart','unless-stopped'),
    }
    if 'policy-service' in services:
        policy=services['policy-service'];policy.pop('ports',None)
        policy['user']='pointsman';policy['cap_drop']=['ALL'];policy['security_opt']=['no-new-privileges:true'];policy['read_only']=True
        policy['tmpfs']=['/tmp:rw,nosuid,nodev,noexec,size=268435456']
    for name,svc in services.items():
        if name not in names and isinstance(svc.get('depends_on'),dict) and 'gateway' in svc['depends_on']:
            svc['depends_on']['gateway']['condition']='service_started'
    if 'prometheus' in services:

        assert prometheus_config is not None and hashlib.sha256(prometheus_config).hexdigest()==STANDARD_PROMETHEUS_SHA256,'custom/missing Prometheus input: preserve and adapt its targets manually'
        prom=services['prometheus']
        found=[v for v in prom.get('volumes',[]) if v.get('target')=='/etc/prometheus/prometheus.yml']
        assert len(found)==1,'review custom Prometheus configuration before rendering'
        found[0].update({'type':'bind','source':str(out/'prometheus.json'),'read_only':True})
    return d,proxy_config(names)
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--input',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--proxy-image',required=True);p.add_argument('--port',type=int,default=8080);a=p.parse_args()
    assert 1024<=a.port<=65535,'unprivileged listening port required'
    out=a.output.resolve();assert not out.exists(),'output already exists; review a fresh rendering'
    doc=json.loads(a.input.read_text());prom=doc['services'].get('prometheus');pc=None
    if prom:
        paths=[v for v in prom.get('volumes',[]) if v.get('target')=='/etc/prometheus/prometheus.yml' and v.get('type')=='bind']
        assert len(paths)==1,'review custom monitoring mounts first'
        pc=Path(paths[0]['source']).read_bytes()
    d,conf=render(doc,out,a.proxy_image,a.port,pc)
    out.mkdir(mode=0o700,parents=False)
    for name,body in [('compose.json',json.dumps(d,indent=2)+'\n'),('haproxy.cfg',conf),('prometheus.json',json.dumps(monitoring_config(),indent=2)+'\n')]:
        fd=os.open(out/name,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(fd,'w') as f:f.write(body)
    # Proxy and Prometheus read non-secret configurations as unprivileged users.
    (out/'haproxy.cfg').chmod(0o644)
    (out/'prometheus.json').chmod(0o644)
    (out/'README.txt').write_text('Rendered, not launched or qualified. Keep compose.json private. Seed each native cache independently. Monitoring targets each replica directly. Admin sessions require affinity and re-login after replica loss. Front the loopback ingress with TLS. See docs/multi-instance.md.\n')
    print('Rendered two replicas; no services started. Output: '+str(out))
if __name__=='__main__':main()
