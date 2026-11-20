#!/usr/bin/env python3
"""Bounded, explicitly invoked calibration recipe runner (Linux, Python3).

No built-in arbitrary HTTP target and no automatic tuning. A reviewed recipe owns
an isolated synthetic fixture, collection, accounting verification and shutdown.
Pin its complete file closure before execution. Hashes are not a sandbox: inspect
the recipe. Never execute a recipe downloaded from an untrusted report.
"""
import argparse, datetime, fcntl, hashlib, json, os, pathlib, re, signal, subprocess, sys, time


def sha(p):
    h = hashlib.sha256()
    with pathlib.Path(p).open('rb') as f:
        for b in iter(lambda: f.read(1024 * 1024), b''): h.update(b)
    return h.hexdigest()


def now(): return datetime.datetime.now(datetime.timezone.utc).isoformat()
def save(p, data):
    with pathlib.Path(p).open('x') as f: json.dump(data, f, indent=2); f.write('\n')


def validate(plan, base):
    assert plan.get('schema') == 'pointsman.capacity-recipe/v1'
    assert plan.get('scope') == 'isolated-simulated-single-gateway' and plan.get('maxSpend') == 0
    assert plan.get('repetitions') == 2 and plan.get('reviewed') is True
    assert isinstance(plan.get('reviewer'), str) and plan['reviewer'].strip()
    for key, lo, hi in [('wallSeconds', 60, 7200), ('stopSeconds', 1, 180), ('minFreeBytes', 5*1024**3, 10**13), ('maxLogBytes', 1024, 64*1024**2)]:
        assert type(plan.get(key)) is int and lo <= plan[key] <= hi, key
    assert isinstance(plan.get('files'), dict) and 3 <= len(plan['files']) <= 10000
    for name, digest in plan['files'].items():
        p = pathlib.PurePosixPath(name)
        assert re.fullmatch(r'[A-Za-z0-9_.\-/]+',name) and not p.is_absolute() and '..' not in p.parts
        f = base / name
        assert f.resolve() == f.absolute() and f.is_file() and re.fullmatch('[a-f0-9]{64}',digest)
        assert sha(f) == digest, 'recipe file differs: '+name
    for key in ('runner','verifier','stopper'):
        assert plan.get(key) in plan['files'] and plan[key].endswith('.py'), key
    assert pathlib.Path(plan['lock']).is_absolute()
    return plan


def run(plan_file, out):
    assert sys.platform == 'linux', 'live calibration recipes require Linux'
    raw = plan_file.read_bytes(); assert len(raw) <= 2*1024*1024
    plan = validate(json.loads(raw), plan_file.parent)
    assert not out.exists(), 'new output required; never retry an attempted directory'
    with open(plan['lock'],'a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        previous = {sig: signal.getsignal(sig) for sig in (signal.SIGINT, signal.SIGTERM)}
        try:
            return run_locked(plan_file, out, raw, plan)
        finally:
            for sig, handler in previous.items(): signal.signal(sig, handler)


def run_locked(plan_file, out, raw, plan):
    out.mkdir(mode=0o700,parents=True); (out/'PLAN.json').write_bytes(raw)
    save(out/'START.json',{'at':now(),'plan_sha256':hashlib.sha256(raw).hexdigest(),'controller_sha256':sha(__file__)})
    abort=[]
    for sig in (signal.SIGINT,signal.SIGTERM): signal.signal(sig,lambda s,f:abort.append(s))
    env={'PATH':os.environ.get('PATH','/usr/bin:/bin'),'HOME':os.environ.get('HOME','/root'),'USER':os.environ.get('USER','root'),'SHELL':'/bin/bash','PYTHONDONTWRITEBYTECODE':'1'}
    summaries=[]
    for n in (1,2):
        try:
            assert not abort, 'stop requested'
            validate(plan,plan_file.parent)
            assert os.statvfs(out).f_bavail*os.statvfs(out).f_frsize>=plan['minFreeBytes'], 'admission disk floor'
        except BaseException as exc:
            save(out/'RESULT.json',{'pass':False,'at':now(),'before_repetition':n,'reason':str(exc),'retry_allowed':False})
            raise
        d=out/f'pass-{n}';d.mkdir(mode=0o700)
        ident='pm-cap-'+hashlib.sha256(str(out).encode()).hexdigest()[:12]+f'-{n}'
        args=['--plan',str(out/'PLAN.json'),'--out',str(d),'--repetition',str(n),'--project',ident]
        def tool(name,more=()):return [sys.executable,str(plan_file.parent/plan[name]),*args,*more]
        free=lambda:os.statvfs(out).f_bavail*os.statvfs(out).f_frsize
        reason=None; start=time.monotonic()
        with (d/'runner.log').open('w') as log:
            p=subprocess.Popen(tool('runner'),env=env,stdout=log,stderr=subprocess.STDOUT,start_new_session=True,close_fds=True)
            while p.poll() is None:
                if abort:reason='operator_signal'
                elif time.monotonic()-start>plan['wallSeconds']:reason='wall_bound'
                elif free()<plan['minFreeBytes']:reason='disk_floor'
                elif (d/'runner.log').stat().st_size>plan['maxLogBytes']:reason='log_bound'
                if reason:
                    save(d/'STOP-REQUEST.json',{'at':now(),'reason':reason})
                    os.killpg(p.pid,signal.SIGTERM)
                    try:p.wait(timeout=plan['stopSeconds'])
                    except subprocess.TimeoutExpired:os.killpg(p.pid,signal.SIGKILL);p.wait()
                    break
                time.sleep(1)
            rc=p.wait()
        save(d/'PROCESS.json',{'at':now(),'exit':rc,'stop':reason,'free_bytes':free()})
        try:
            assert rc==0 and reason is None,'runner failed or stopped'
            validate(plan,plan_file.parent)
            pair=[]
            for v in (1,2):
                target=d/f'verify-{v}.json'
                with (d/f'verifier-{v}.log').open('w') as log:
                    result=subprocess.run(tool('verifier',['--result',str(target)]),env=env,stdout=log,stderr=subprocess.STDOUT,timeout=plan['wallSeconds'],close_fds=True)
                assert result.returncode==0,'verification failed'
                assert not abort, 'stop requested during verification'
                receipt=json.loads(target.read_text());assert receipt.get('pass') is True and receipt.get('checks') and all(x is True for x in receipt['checks'].values())
                pair.append(receipt)
            assert pair[0]==pair[1],'independent readbacks differ'
            summaries.append(pair[0])
        except BaseException as exc:
            # Stop only this recipe's project, preserving its data; never proceed to repetition2.
            stop_exit=None; stop_error=None
            try:
                with (d/'stopper.log').open('w') as log:
                    stopped=subprocess.run(tool('stopper'),env=env,stdout=log,stderr=subprocess.STDOUT,timeout=plan['stopSeconds']+30,close_fds=True)
                stop_exit=stopped.returncode
            except BaseException as stop_exc: stop_error=repr(stop_exc)
            save(out/'RESULT.json',{'pass':False,'at':now(),'stopped_after':n,'stopper_exit':stop_exit,'stopper_error':stop_error,'reason':str(exc),'retry_allowed':False})
            raise
    save(out/'RESULT.json',{'pass':True,'at':now(),'repetitions':2,'readbacks_per_repetition':2,'scope':plan['scope'],'endurance':False,'summaries':summaries})


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan',type=pathlib.Path,required=True);parser.add_argument('--out',type=pathlib.Path,required=True)
    parser.add_argument('--execute-reviewed-recipe',action='store_true')
    args=parser.parse_args()
    if not args.execute_reviewed_recipe:validate(json.loads(args.plan.read_text()),args.plan.resolve().parent);print('PLAN_VALID_NO_WORKLOAD_STARTED')
    else:run(args.plan.resolve(),args.out.resolve())
