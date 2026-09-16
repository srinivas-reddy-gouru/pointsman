#!/usr/bin/env python3
"""WHERE DOES A PROVIDER CALL WAIT? Contemporaneous, read-only samples of the gateway -> fixture path.

Written for the recovery-failure investigation of 16 September. The retained receipts showed WireMock's own
handler time flat through recovery while the gateway-observed call time grew to seconds, on both sides of the
handler. The handler timing cannot say where that wait sits: the gateway's HTTP client, the docker-proxy hop, or
WireMock's accept and flush threads, which its `timing` does not cover. Each hop has a kernel socket queue, so this
records them all, from every vantage point, every INTERVAL seconds:

  gw_client     host netns, dport 8089       Recv-Q = response bytes the GATEWAY has not read yet
  proxy_front   host netns, sport 8089       Recv-Q = request bytes docker-proxy has not read yet
  proxy_back    host netns, dport 8080 (bridge) Recv-Q = response bytes docker-proxy has not read yet
  fixture       fixture netns, sport 8080    Recv-Q = request bytes WIREMOCK has not read yet
  *_listen      the listening sockets        Recv-Q = connections waiting in the accept backlog

and, per process (the two gateways, WireMock, docker-proxy), cumulative CPU ticks grouped by thread name with digits
folded (GC threads, Jetty qtp workers, async-response workers, carrier threads), plus RSS. Reads only /proc and
`ss`; changes nothing in the fixture or the gateway. Its own CPU cost is recorded at exit so it can be judged.

Usage: EVIDENCE=<dir> PROJECT=<compose project> [INTERVAL=5] provider-path-sampler.py
Stops when $EVIDENCE/status carries a TERMINAL line, or the fixture container is gone after it was seen.
"""
import csv, os, re, subprocess, sys, time

EVIDENCE = os.environ["EVIDENCE"]
PROJECT = os.environ.get("PROJECT", "fault")
INTERVAL = float(os.environ.get("INTERVAL", "5"))
HERE = os.path.dirname(os.path.abspath(__file__))
CLK = os.sysconf("SC_CLK_TCK")


def sh(args):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=10).stdout
    except Exception:
        return ""


def fixture_pid():
    out = sh(["docker", "inspect", "-f", "{{.State.Pid}}", f"{PROJECT}-wiremock-1"]).strip()
    return int(out) if out.isdigit() and out != "0" else None


def proxy_pid():
    for line in sh(["ps", "-eo", "pid,args"]).splitlines():
        if "docker-proxy" in line and "-host-port 8089" in line:
            return int(line.split()[0])
    return None


def gateway_pids():
    try:
        with open(os.path.join(HERE, ".gateway-pids")) as f:
            return [int(x) for x in f.read().split() if x.isdigit()]
    except OSError:
        return []


def queues(args):
    """count, sum Recv-Q, sum Send-Q, sockets with Recv-Q > 0, max Recv-Q"""
    n = rq = sq = busy = mx = 0
    for line in sh(args).splitlines():
        parts = line.split()
        # With a `state` filter ss omits the State column, so Recv-Q is the first field; without one it is second.
        if parts and not parts[0].isdigit():
            parts = parts[1:]
        if len(parts) < 4 or not parts[0].isdigit() or not parts[1].isdigit():
            continue
        r, s = int(parts[0]), int(parts[1])
        n += 1; rq += r; sq += s; mx = max(mx, r)
        if r > 0:
            busy += 1
    return [n, rq, sq, busy, mx]


def listen_backlog(args):
    for line in sh(args).splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[1].isdigit():
            return int(parts[1])
    return ""


def thread_groups(pid):
    groups = {}
    try:
        tasks = os.listdir(f"/proc/{pid}/task")
    except OSError:
        return None, None
    for tid in tasks:
        try:
            with open(f"/proc/{pid}/task/{tid}/stat") as f:
                raw = f.read()
        except OSError:
            continue
        name = raw[raw.index("(") + 1:raw.rindex(")")]
        fields = raw[raw.rindex(")") + 2:].split()
        ticks = int(fields[11]) + int(fields[12])
        key = re.sub(r"\d+", "N", name)
        c = groups.setdefault(key, [0, 0])
        c[0] += ticks; c[1] += 1
    rss = ""
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    rss = int(line.split()[1])
    except OSError:
        pass
    return groups, rss


def terminal():
    try:
        with open(os.path.join(EVIDENCE, "status")) as f:
            return any(l.startswith("TERMINAL ") for l in f)
    except OSError:
        return False


def main():
    qpath = os.path.join(EVIDENCE, "path-samples.csv")
    tpath = os.path.join(EVIDENCE, "thread-cpu.csv")
    qcols = ["epoch_ms"]
    for v in ("gw_client", "proxy_front", "proxy_back", "fixture"):
        qcols += [f"{v}_conns", f"{v}_recvq", f"{v}_sendq", f"{v}_recvq_busy", f"{v}_recvq_max"]
    qcols += ["proxy_listen_backlog", "fixture_listen_backlog"]
    seen_fixture = False
    fpid = None
    with open(qpath, "w", newline="") as qf, open(tpath, "w", newline="") as tf:
        qw, tw = csv.writer(qf), csv.writer(tf)
        qw.writerow(qcols)
        tw.writerow(["epoch_ms", "process", "pid", "thread_group", "threads", "cpu_ticks_cumulative", "rss_kb"])
        tw.writerow(["", "clock_ticks_per_second", "", "", "", CLK, ""])
        while True:
            if terminal():
                break
            # `docker inspect` is most of this sampler's cost, so the pid is re-resolved only when its process is gone.
            if not (seen_fixture and fpid and os.path.exists(f"/proc/{fpid}")):
                fpid = fixture_pid()
            if fpid is None:
                if seen_fixture:
                    break
                time.sleep(INTERVAL)
                continue
            seen_fixture = True
            now = int(time.time() * 1000)
            row = [now]
            row += queues(["ss", "-tnH", "state", "established", "( dport = :8089 )"])
            row += queues(["ss", "-tnH", "state", "established", "( sport = :8089 )"])
            row += queues(["ss", "-tnH", "state", "established", "( dport = :8080 and dst 172.16.0.0/12 )"])
            netns = ["nsenter", "-t", str(fpid), "-n"]
            row += queues(netns + ["ss", "-tnH", "state", "established", "( sport = :8080 )"])
            row.append(listen_backlog(["ss", "-tlnH", "( sport = :8089 )"]))
            row.append(listen_backlog(netns + ["ss", "-tlnH", "( sport = :8080 )"]))
            qw.writerow(row); qf.flush()
            procs = [("fixture", fpid), ("docker_proxy", proxy_pid())]
            procs += [(f"gateway_{i}", p) for i, p in enumerate(gateway_pids())]
            for label, pid in procs:
                if not pid:
                    continue
                groups, rss = thread_groups(pid)
                if groups is None:
                    continue
                for key, (ticks, count) in sorted(groups.items()):
                    tw.writerow([now, label, pid, key, count, ticks, rss])
            tf.flush()
            time.sleep(INTERVAL)
    t = os.times()
    with open(os.path.join(EVIDENCE, "path-sampler-cost.txt"), "w") as f:
        f.write(f"sampler own cpu: user {t.user:.2f}s system {t.system:.2f}s; "
                f"children (ss, docker, nsenter) user {t.children_user:.2f}s system {t.children_system:.2f}s\n")


if __name__ == "__main__":
    sys.exit(main())
