#!/usr/bin/env python3
"""THE INDEPENDENT INGRESS GENERATOR: load from ANOTHER MACHINE, through TLS, over the real network.

Every same-host result this project holds was produced by a generator sharing the gateway's kernel, loopback and
CPU budget. That rig measures gateway cost well and deployment capacity not at all: no TLS terminator, no real
round trip, no disconnect that arrives as an actual reset. This runs on the operator's own machine and speaks to
the TLS endpoint run-ingress.sh publishes, so what it measures is the deployment.

WHAT IT REFUSES TO CONFUSE. Three outcomes look alike in a naive generator and are reported apart here:
  * a GATEWAY refusal (an HTTP status the gateway chose - 503 overloaded is the intake gate doing its job);
  * a NETWORK failure (reset, timeout, TLS error) - the path, not the gateway;
  * GENERATOR SATURATION (no connection free inside the pool bound) - this program's own limit, never counted
    against the gateway and never reported as throughput.
The scheduler records its own LAG (how far behind the intended arrival schedule it fell). Sustainable throughput
is the rate at which lag stays bounded; a rate whose lag grows is a rate the path did not hold, whatever the
status codes say.

COHORT SEMANTICS MIRROR MixedWorkload EXACTLY (share table, selection formula, abort points), so the evidence is
judgeable by the shipped reconciler rather than only by timings:
  syn 45  non-streaming, unique prompt      ssl 5   streaming, a pause before every line (slow consumer)
  hit 15  non-streaming, repeated prompt    ssc 5   streaming, disconnected after the first content chunk
  sse 20  streaming, read to [DONE]         syc 5   non-streaming, aborted before the provider could answer
                                            big 5   non-streaming, a prompt of several thousand characters

OUTPUT. Two files, deliberately:
  client-outcomes.csv   the harness's own columns and cohort codes, WARMUP/MEASURED only - the reconciler reads it
  ingress-phases.csv    every request with its real phase (warmup, measured, overload, recovery) and lag - mine
"""
import argparse, asyncio, csv, json, os, random, ssl, statistics, sys, time
from urllib.parse import urlparse

HEADER = ("client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,"
          "id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars")
# Declaration order and shares of MixedWorkload.Cohort; pick() is floorMod(n*37,100) against the cumulative table.
COHORTS = [("syn", 45), ("hit", 15), ("sse", 20), ("ssl", 5), ("ssc", 5), ("syc", 5), ("big", 5)]
STREAMING = {"sse", "ssl", "ssc"}
REPEAT_PROMPTS = ["ingress repeat prompt %d: summarise the state of the system" % i for i in range(50)]


def pick_cohort(n, shares):
    slot = (n * 37) % 100
    upper = 0
    for code, _ in COHORTS:
        upper += shares.get(code, 0)
        if slot < upper:
            return code
    raise SystemExit("mix does not cover slot %d" % slot)


def prompt_for(cohort, n, large_words, run_id):
    """Unique cohorts carry the RUN id, the repeat cohort deliberately does not.

    Without the run id the prompts were a function of the request number alone, so a second run replayed the
    first one's prompts and every cohort reported a level-one cache hit - the miss path went unexercised and the
    smoke looked better than it was. The repeat cohort keeps stable text on purpose: it exists to be served
    from the cache.
    """
    if cohort == "hit":
        return REPEAT_PROMPTS[n % len(REPEAT_PROMPTS)]
    if cohort == "big":
        rng = random.Random(n * 40503 + 17)
        return "ingress-large %s " % run_id + " ".join("w%d" % rng.randrange(50000) for _ in range(large_words))
    return "ingress unique %s/%d: %s" % (run_id, n, random.Random(n).randrange(10 ** 9))


class Outcome:
    __slots__ = ("cid", "cohort", "phase", "replica", "started_ms", "latency_ms", "status", "error",
                 "id_echoed", "cache", "chunks", "done", "cancelled", "prompt_chars", "lag_ms", "diagnostic")

    def __init__(self, **kw):
        for k in self.__slots__:
            setattr(self, k, kw.get(k))

    def csv_row(self):
        return "%s,%s,%s,%s,%d,%d,%d,%s,%s,%s,%d,%s,%s,%d" % (
            self.cid, self.cohort, "MEASURED" if self.phase == "measured" else "WARMUP", self.replica,
            self.started_ms, self.latency_ms, self.status, self.error, self.id_echoed, self.cache,
            self.chunks, "yes" if self.done else "no", "yes" if self.cancelled else "no", self.prompt_chars)


class ConnectionFailure(Exception):
    """A pre-HTTP failure, with TCP and TLS establishment kept distinguishable."""
    def __init__(self, phase, original, local_address=None, peer_address=None):
        super().__init__(str(original))
        self.phase, self.original = phase, original
        self.local_address, self.peer_address = local_address, peer_address


class Endpoint:
    """One TLS target and its connection pool. HTTP/1.1 with keep-alive: one request per connection at a time."""

    def __init__(self, url, letter, max_conn, connect_timeout=30.0):
        u = urlparse(url)
        self.host, self.port, self.letter = u.hostname, u.port or 443, letter
        self.ctx = ssl.create_default_context()
        # A per-run self-signed certificate: this exercises TLS TERMINATION, not certificate validation. Stated
        # here and in the report rather than left for a reader to infer from a missing CA.
        self.ctx.check_hostname = False
        self.ctx.verify_mode = ssl.CERT_NONE
        self.ctx.set_alpn_protocols(["http/1.1"])   # deterministic: nginx offers h2 and we do not speak it
        self.idle = []
        self.open_count = 0
        self.max_conn = max_conn
        self.connect_timeout = connect_timeout
        self.saturated = 0
        self.handshakes = 0

    async def acquire(self):
        while self.idle:
            reader, writer = self.idle.pop()
            if not writer.is_closing():
                return reader, writer
            self.open_count -= 1
        if self.open_count >= self.max_conn:
            self.saturated += 1
            return None
        self.open_count += 1
        phase, writer = 'tcp', None
        local_address = peer_address = None
        try:
            # One shared deadline, not a fresh timeout for each stage. No HTTP bytes are
            # written until TLS has completed; splitting the stages is diagnostic only.
            async with asyncio.timeout(self.connect_timeout):
                reader, writer = await asyncio.open_connection(self.host, self.port)
                local_address = writer.get_extra_info('sockname')
                peer_address = writer.get_extra_info('peername')
                phase = 'tls'
                await writer.start_tls(self.ctx, server_hostname=self.host)
                if writer.get_extra_info('ssl_object') is None:
                    raise ConnectionError("TLS transport closed before handshake completed")
            self.handshakes += 1
            return reader, writer
        except BaseException as exc:
            self.open_count -= 1
            if writer is not None:
                try:
                    writer.close()
                except Exception:
                    pass   # retain the original failure/cancellation and return pool capacity
            if isinstance(exc, Exception):
                raise ConnectionFailure(phase, exc, local_address, peer_address) from exc
            raise

    def release(self, reader, writer, reusable):
        if reusable and not writer.is_closing():
            self.idle.append((reader, writer))
        else:
            self.open_count -= 1
            try:
                writer.close()
            except Exception:
                pass

    async def close_all(self):
        for _, writer in self.idle:
            try:
                writer.close()
            except Exception:
                pass
        self.idle.clear()


async def read_headers(reader):
    raw = await reader.readuntil(b"\r\n\r\n")
    head = raw.decode("latin-1").split("\r\n")
    status = int(head[0].split(" ")[1])
    headers = {}
    for line in head[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return status, headers


async def read_body_fixed(reader, n):
    return await reader.readexactly(n) if n else b""


async def stream_lines(reader, chunked, content_length):
    """Yields decoded lines from a chunked or fixed-length body, so SSE can be consumed incrementally."""
    buf = b""
    remaining = content_length if not chunked else None
    while True:
        if chunked:
            size_line = await reader.readuntil(b"\r\n")
            size = int(size_line.strip().split(b";")[0], 16)
            if size == 0:
                while await reader.readuntil(b"\r\n") != b"\r\n":
                    pass
                break
            data = await reader.readexactly(size + 2)
            buf += data[:-2]
        else:
            if remaining == 0:
                break
            data = await reader.read(min(65536, remaining))
            if not data:
                raise asyncio.IncompleteReadError(buf, remaining)
            remaining -= len(data)
            buf += data
        while b"\n" in buf:
            line, buf = buf.split(b"\n", 1)
            yield line.decode("utf-8", "replace").rstrip("\r")

    if buf:
        yield buf.decode("utf-8", "replace").rstrip("\r")


async def one_request(ep, cohort, n, phase, cid, key, model, cfg, lag_ms):
    # Bound the WHOLE request, including an SSE body that stops producing bytes.
    started = time.time()
    try:
        return await asyncio.wait_for(
            _one_request(ep, cohort, n, phase, cid, key, model, cfg, lag_ms), cfg.timeout)
    except asyncio.TimeoutError:
        return Outcome(cid=cid, cohort=cohort, phase=phase, replica=ep.letter,
                       started_ms=int(started * 1000), latency_ms=int((time.time() - started) * 1000),
                       status=-1, error="request_timeout", id_echoed="no", cache="(absent)",
                       chunks=0, done=False, cancelled=False,
                       prompt_chars=len(prompt_for(cohort, n, cfg.large_words, cfg.run_id)),
                       lag_ms=lag_ms), "network"


async def _one_request(ep, cohort, n, phase, cid, key, model, cfg, lag_ms):
    body_obj = {"model": model, "temperature": 0.0,
                "messages": [{"role": "user", "content": prompt_for(cohort, n, cfg.large_words, cfg.run_id)}]}
    if cohort in STREAMING:
        body_obj["stream"] = True
    body = json.dumps(body_obj).encode()
    prompt_chars = len(body_obj["messages"][0]["content"])
    started = time.time()
    out = dict(cid=cid, cohort=cohort, phase=phase, replica=ep.letter, started_ms=int(started * 1000),
               status=-1, error="(none)", id_echoed="no", cache="(absent)", chunks=0, done=False,
               cancelled=False, prompt_chars=prompt_chars, lag_ms=lag_ms)
    try:
        got = await ep.acquire()
    except Exception as e:
        out.update(status=-1, error="connect_failed", latency_ms=int((time.time() - started) * 1000))
        # This is before request bytes are written. Preserve transport evidence separately
        # from the verdict; never silently retry or turn a failed connection into a success.
        original = e.original if isinstance(e, ConnectionFailure) else e
        out['diagnostic'] = dict(stage='connect', exception_type=type(original).__name__,
                                 exception_message=str(original)[:1024], errno=getattr(original, 'errno', None))
        if isinstance(e, ConnectionFailure):
            out['diagnostic'].update(connection_phase=e.phase, local_address=e.local_address,
                                     peer_address=e.peer_address)
        return Outcome(**out), "network"
    if got is None:
        out.update(error="generator_saturated", latency_ms=int((time.time() - started) * 1000))
        out['diagnostic'] = dict(stage='not_acquired')   # no connection was obtained: no request byte was written
        return Outcome(**out), "saturated"
    reader, writer = got
    reusable = False
    try:
        head = ("POST /v1/chat/completions HTTP/1.1\r\nHost: %s\r\nAuthorization: Bearer %s\r\n"
                "Content-Type: application/json\r\nX-Request-ID: %s\r\nContent-Length: %d\r\n"
                "Accept: %s\r\nConnection: keep-alive\r\n\r\n"
                % (ep.host, key, cid, len(body), "text/event-stream" if cohort in STREAMING else "application/json"))
        writer.write(head.encode() + body)
        await writer.drain()

        if cohort == "syc":
            # The client goes away before the provider could have answered: the abort IS the test. But when the
            # GATEWAY answers inside that window (an intake shed is ~1 ms), that answer is recorded as what it is
            # rather than overwritten by the abort (batch 53, run b6-ingress: 119 shed requests were logged as
            # client aborts and could only be reconciled in aggregate against gateway_intake_shed_total).
            try:
                status, headers = await asyncio.wait_for(read_headers(reader), timeout=cfg.sync_abort_ms / 1000.0)
            except asyncio.TimeoutError:
                writer.close()
                out.update(status=-1, error="client_abort", cancelled=True,
                           latency_ms=int((time.time() - started) * 1000))
                return Outcome(**out), "abort"
        else:
            status, headers = await asyncio.wait_for(read_headers(reader), timeout=cfg.timeout)
        out["status"] = status
        out["id_echoed"] = "yes" if headers.get("x-request-id") == cid else "no"
        out["cache"] = headers.get("x-cache", "(absent)")
        out["diagnostic"] = {k: headers.get(k) for k in
            ('content-type', 'x-cache-semantic', 'x-cache-similarity', 'x-cache-threshold')}

        chunked = headers.get("transfer-encoding", "").lower() == "chunked"
        length = int(headers.get("content-length", 0) or 0)

        if cohort in STREAMING and status == 200:
            async for line in stream_lines(reader, chunked, length):
                if cohort == "ssl" and cfg.slow_pause_ms > 0:
                    await asyncio.sleep(cfg.slow_pause_ms / 1000.0)
                if not line.startswith("data:"):
                    continue
                data = line[5:].strip()
                if data == "[DONE]":
                    # Recorded, but the loop KEEPS READING so the chunked terminator is consumed. Breaking here
                    # left the frame half-read on a connection this pool then reused, and the next response began
                    # mid-frame - 16 of 132 requests in the first smoke died that way.
                    out["done"] = True
                    continue
                out["chunks"] += 1
                event = json.loads(data)
                if "error" in event:
                    out["error"] = event["error"].get("code") or "stream_error"
                if cohort == "ssc" and '"content"' in data:
                    out["cancelled"] = True      # closing the socket here is the disconnect under test
                    break
            reusable = out["done"] and not out["cancelled"]
        else:
            payload = await asyncio.wait_for(read_body_fixed(reader, length) if not chunked
                                             else _drain_chunked(reader), timeout=cfg.timeout)
            if status != 200:
                out["error"] = _error_code(payload, headers.get('content-type', ''))
                out["diagnostic"]["error_body"] = payload[:8192].decode('utf-8', 'replace')
            reusable = True
        out["latency_ms"] = int((time.time() - started) * 1000)
        return Outcome(**out), ("gateway" if status == 200 else "refused")
    except (asyncio.TimeoutError, asyncio.IncompleteReadError, ConnectionError, ssl.SSLError, OSError) as e:
        out.update(status=-1, error=type(e).__name__.lower()[:24],
                   latency_ms=int((time.time() - started) * 1000))
        out.setdefault('diagnostic', {}).update(stage='exchange', exception_type=type(e).__name__,
                                              exception_message=str(e)[:1024], errno=getattr(e, 'errno', None))
        return Outcome(**out), "network"
    finally:
        ep.release(reader, writer, reusable)


async def _drain_chunked(reader):
    parts = []
    async for line in stream_lines(reader, True, 0):
        parts.append(line)
    return "\n".join(parts).encode()


def _error_code(payload, content_type='application/json'):
    """Before first content the gateway can return a non-200 SSE error envelope."""
    try:
        raw = payload.decode('utf-8', 'replace')
        if content_type.split(';')[0].strip().lower() == 'text/event-stream':
            for block in raw.replace('\r\n', '\n').split('\n\n'):
                data = '\n'.join(line[5:].lstrip() for line in block.splitlines() if line.startswith('data:'))
                if not data or data == '[DONE]': continue
                event = json.loads(data)
                code = event.get('error', {}).get('code')
                if isinstance(code, str) and code: return code
            return '(none)'
        code = json.loads(raw).get('error', {}).get('code')
        return code if isinstance(code, str) and code else '(none)'
    except (ValueError, AttributeError, TypeError):
        return '(none)'


async def run_phase(name, rate, seconds, eps, key, model, cfg, counter, sink, stats):
    """Constant arrival rate. Requests are SCHEDULED, so falling behind is measured rather than hidden."""
    t0 = time.monotonic()
    tasks = set()
    i = 0
    while True:
        due = t0 + i / rate
        now = time.monotonic()
        if due - now > 0:
            await asyncio.sleep(due - now)
        lag_ms = int(max(0.0, time.monotonic() - due) * 1000)
        stats.setdefault(name, {"lag": []})["lag"].append(lag_ms)
        n = next(counter)
        cohort = pick_cohort(n, cfg.shares)
        ep = eps[n % len(eps)]
        cid = "ing-%s-%s-%s-%d" % (cfg.run_id, cohort, ep.letter, n)
        task = asyncio.create_task(one_request(ep, cohort, n, name, cid, key, model, cfg, lag_ms))
        tasks.add(task)
        task.add_done_callback(lambda t: (tasks.discard(t), sink(t)))
        i += 1
        if time.monotonic() - t0 >= seconds:
            break
    if tasks:
        # one_request bounds every task; gather ensures every callback writes before closing files.
        await asyncio.gather(*tasks, return_exceptions=True)
        await asyncio.sleep(0)
    return i


async def main():
    p = argparse.ArgumentParser()
    p.add_argument("--evidence", required=True)
    p.add_argument("--env-file", required=True, help="ingress.env written by run-ingress.sh up")
    p.add_argument("--rate", type=float, default=50.0)
    p.add_argument("--warmup", type=int, default=120)
    p.add_argument("--measured", type=int, default=600)
    p.add_argument("--overload-multiple", type=float, default=3.0)
    p.add_argument("--overload", type=int, default=120)
    p.add_argument("--recovery", type=int, default=180)
    p.add_argument("--max-conn", type=int, default=400)
    p.add_argument("--timeout", type=float, default=60.0)
    p.add_argument("--connect-timeout-seconds", type=float, default=30.0,
                   help="one shared deadline for TCP plus TLS establishment; no retry")
    p.add_argument("--slow-pause-ms", type=int, default=100)
    p.add_argument("--sync-abort-ms", type=int, default=100)
    p.add_argument("--large-words", type=int, default=1200)
    p.add_argument("--p99-ms", type=int, default=5000)
    p.add_argument("--slow-p99-ms", type=int, default=10000)
    p.add_argument("--max-lag-p99-ms", type=int, default=250)
    p.add_argument("--mix", default="syn=45,hit=15,sse=20,ssl=5,ssc=5,syc=5,big=5")
    cfg = p.parse_args()
    cfg.shares = {k: int(v) for k, v in (s.split("=") for s in cfg.mix.split(","))}
    if set(cfg.shares) - {c for c, _ in COHORTS} or any(v < 0 for v in cfg.shares.values()):
        raise SystemExit("unknown or negative cohort share")
    if sum(cfg.shares.values()) != 100:
        raise SystemExit("mix shares sum to %d, not 100" % sum(cfg.shares.values()))
    if min(cfg.rate, cfg.timeout, cfg.connect_timeout_seconds, cfg.overload_multiple, cfg.p99_ms,
           cfg.slow_p99_ms, cfg.max_lag_p99_ms) <= 0 or cfg.max_conn < 2:
        raise SystemExit("rates, deadlines, bounds and connection capacity must be positive")
    if cfg.connect_timeout_seconds > cfg.timeout:
        raise SystemExit("connection deadline cannot exceed the whole-request deadline")
    if min(cfg.warmup, cfg.measured, cfg.overload, cfg.recovery, cfg.slow_pause_ms,
           cfg.sync_abort_ms, cfg.large_words) < 0:
        raise SystemExit("durations and sizes must be nonnegative")
    cfg.run_id = "%x" % time.time_ns()

    env = {}
    for line in open(cfg.env_file):
        if "=" in line:
            k, v = line.strip().split("=", 1)
            env[k] = v
    # INGRESS_A/INGRESS_B may each be a COMMA-SEPARATED list of equivalent URLs for the same replica. That exists
    # for the tunnelled variant: when the deployment's port cannot be reached directly, several forwarded ports
    # spread the traffic over several transport connections instead of one, so the transport's own head-of-line
    # blocking is reduced rather than silently reported as the gateway's latency.
    eps = []
    for letter in ("A", "B"):
        urls = [u.strip() for u in env["INGRESS_" + letter].split(",") if u.strip()]
        per = max(1, cfg.max_conn // (2 * len(urls)))
        eps.extend(Endpoint(u, letter, per, cfg.connect_timeout_seconds) for u in urls)
    os.makedirs(cfg.evidence, exist_ok=True)
    outcomes_path = os.path.join(cfg.evidence, "client-outcomes.csv")
    phases_path = os.path.join(cfg.evidence, "ingress-phases.csv")
    oc = open(outcomes_path, "w"); oc.write(HEADER + "\n")
    ph = open(phases_path, "w"); ph.write("client_request_id,cohort,phase,replica,started_at_ms,latency_ms,"
                                          "http_status,error_code,outcome_class,lag_ms\n")
    diagnostics = open(os.path.join(cfg.evidence, 'ingress-diagnostics.jsonl'), 'w')
    tally = {}
    stats = {}
    errors = {}

    def sink(task):
        try:
            outcome, klass = task.result()
        except Exception as e:
            # A generator fault is this program's bug, never the gateway's result: counted apart AND named, so it
            # can be fixed rather than averaged into a verdict.
            tally["generator_error"] = tally.get("generator_error", 0) + 1
            key = "%s: %s" % (type(e).__name__, str(e)[:80])
            errors[key] = errors.get(key, 0) + 1
            return
        tally[klass] = tally.get(klass, 0) + 1
        if outcome is None:
            return
        # EVERY phase is written here, not just the measured one: the reconciler judges "one ledger row per client
        # request" across the whole run, and a file holding only part of the traffic makes the rest look like ledger
        # rows nobody asked for. The phase COLUMN still says MEASURED only for the measured window, so the harness's
        # cohort gates keep their meaning. (The first ingress run omitted overload and recovery and reconciled as
        # RULES BROKEN for exactly that reason.)
        oc.write(outcome.csv_row() + "\n")
        # Retain cache decisions for every request; error bodies only for synthetic non-200s.
        diagnostics.write(json.dumps(dict(client_request_id=outcome.cid,
                            phase=outcome.phase, **(outcome.diagnostic or {}))) + '\n')
        ph.write("%s,%s,%s,%s,%d,%d,%d,%s,%s,%d\n" % (
            outcome.cid, outcome.cohort, outcome.phase, outcome.replica, outcome.started_ms,
            outcome.latency_ms if outcome.latency_ms is not None else -1, outcome.status, outcome.error, klass, outcome.lag_ms))
        key = (outcome.phase, klass)
        stats.setdefault("lat", {}).setdefault(outcome.phase, []).append(outcome.latency_ms or 0)
        stats.setdefault("byphase", {}).setdefault(key, 0)
        stats["byphase"][key] += 1

    counter = iter(range(10 ** 9))
    plan = [("warmup", cfg.rate, cfg.warmup), ("measured", cfg.rate, cfg.measured),
            ("overload", cfg.rate * cfg.overload_multiple, cfg.overload), ("recovery", cfg.rate, cfg.recovery)]
    with open(os.path.join(cfg.evidence, "ingress-profile.json"), "w") as f:
        json.dump({"plan": plan, "shares": cfg.shares, "p99_ms": cfg.p99_ms,
                   "slow_p99_ms": cfg.slow_p99_ms, "max_lag_p99_ms": cfg.max_lag_p99_ms,
                   "timeout_seconds": cfg.timeout, "connect_timeout_seconds": cfg.connect_timeout_seconds,
                   "replica_column": "client target group; balanced ingress does not identify the serving replica",
                   "tls": "self-signed, certificate verification disabled; HTTP/1.1"}, f, indent=2)
    offered = {}
    print("ingress generator: %s -> %s and %s" % (cfg.run_id, env["INGRESS_A"], env["INGRESS_B"]), flush=True)
    for name, rate, seconds in plan:
        if seconds <= 0:
            continue
        t = time.time()
        sent = await run_phase(name, rate, seconds, eps, env["INGRESS_KEY"], env["INGRESS_MODEL"], cfg,
                               counter, sink, stats)
        offered[name] = sent
        lag = sorted(stats.get(name, {}).get("lag", [0]))
        lat = sorted(stats.get("lat", {}).get(name, [0]))
        print("%-9s rate=%6.1f/s sent=%6d in %5.1fs  lag p50=%dms p99=%dms max=%dms  latency p50=%dms p99=%dms"
              % (name, rate, sent, time.time() - t,
                 statistics.median(lag), lag[int(len(lag) * 0.99)] if lag else 0, max(lag) if lag else 0,
                 lat[len(lat) // 2] if lat else 0, lat[int(len(lat) * 0.99)] if lat else 0), flush=True)
    for ep in eps:
        await ep.close_all()
    oc.close(); ph.close(); diagnostics.close()

    summary = {"run_id": cfg.run_id, "target": env["INGRESS_A"], "rate": cfg.rate,
               "offered_by_phase": offered,
               "outcome_classes": tally,
               "generator_errors": errors,
               "generator_saturation": sum(ep.saturated for ep in eps),
               "tls_handshakes": sum(ep.handshakes for ep in eps),
               "phases": {name: {"lag_max_ms": max(stats.get(name, {}).get("lag", [0])),
                                 "lag_p99_ms": sorted(stats.get(name, {}).get("lag", [0]))[
                                     int(len(stats.get(name, {}).get("lag", [0])) * 0.99)]}
                          for name, _, s in plan if s > 0},
               "by_phase_class": {"%s/%s" % k: v for k, v in stats.get("byphase", {}).items()}}
    with open(os.path.join(cfg.evidence, "ingress-summary.json"), "w") as f:
        json.dump(summary, f, indent=2)
    print(json.dumps(summary, indent=2))
    import subprocess
    from pathlib import Path
    return subprocess.call([sys.executable, str(Path(__file__).with_name("ingress-verdict.py")), cfg.evidence])

if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
