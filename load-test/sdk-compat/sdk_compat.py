"""The OpenAI Python SDK (locked: uv.lock, openai==3.28.0) against a Pointsman gateway whose provider is a FAKE.

SDK INTEROPERABILITY, not real-provider compatibility: nothing here reaches a real model or spends money. Run by
run-sdk-compat-probe.sh inside a container on the host network. Arguments: GATEWAY_BASE KEYS_JSON MARK OUT_JSON.
KEYS_JSON names the keys the driver issued: main, rpm (rate_limit_rpm 2), retry (dedicated, so its ledger rows count
its attempts exactly), restricted (allowed_models [gpt-load]).

Each case records what the SDK raised or returned; the driver judges the server side (ledger rows per key, provider
receipts per marker) so every ACTUAL attempt, retries included, is accounted. SDK retries are bounded explicitly per case;
nothing here assumes exactly-once provider execution after an ambiguous failure (a client timeout may follow a send the
provider received - the driver records that, it does not hide it).
"""
import json
import sys
import time

import openai

BASE, KEYS, MARK, OUT = sys.argv[1], json.load(open(sys.argv[2])), sys.argv[3], sys.argv[4]
results = {"openai_version": openai.__version__}


def client(key, **kw):
    return openai.OpenAI(base_url=BASE + "/v1", api_key=key, **kw)


def err(e):
    body = getattr(e, "body", None)
    code = body.get("code") if isinstance(body, dict) else None
    return {"type": type(e).__name__, "status": getattr(e, "status_code", None), "code": code,
            "message": str(getattr(e, "message", e))[:400],
            "retry_after": (getattr(e, "response", None).headers.get("retry-after")
                            if getattr(e, "response", None) is not None else None)}


def case(name, fn):
    t = time.time()
    try:
        results[name] = {"ok": True, **fn()}
    except Exception as e:   # recorded, judged by the driver
        results[name] = {"ok": False, "error": err(e)}
    results[name]["elapsed_s"] = round(time.time() - t, 2)
    print(name, json.dumps(results[name])[:300], flush=True)


def sync_call():
    r = client(KEYS["main"], max_retries=0).chat.completions.create(
        model="gpt-load", messages=[{"role": "user", "content": MARK + " sync"}], extra_headers={"X-Request-ID": MARK + "-sync"})
    return {"id": r.id, "content": r.choices[0].message.content, "finish": r.choices[0].finish_reason,
            "usage": r.usage.total_tokens if r.usage else None}


def stream_call():
    s = client(KEYS["main"], max_retries=0).chat.completions.create(
        model="gpt-load", stream=True, messages=[{"role": "user", "content": MARK + " stream"}],
        extra_headers={"X-Request-ID": MARK + "-stream"})
    chunks, text, finish = 0, "", None
    for c in s:   # ends only when the SDK parsed [DONE]; an SSE error event raises instead
        chunks += 1
        if c.choices:
            text += c.choices[0].delta.content or ""
            finish = c.choices[0].finish_reason or finish
    return {"chunks": chunks, "text_len": len(text), "finish": finish, "terminated": True}


def bad_key():
    client("pm-invalid-key-" + MARK, max_retries=0).chat.completions.create(
        model="gpt-load", messages=[{"role": "user", "content": MARK + " badkey"}])
    return {}


def denied_model():
    client(KEYS["restricted"], max_retries=0).chat.completions.create(
        model="gpt-other", messages=[{"role": "user", "content": MARK + " denied"}])
    return {}


def provider_400():
    client(KEYS["main"], max_retries=0).chat.completions.create(
        model="gpt-load", messages=[{"role": "user", "content": MARK + " PROVIDER400"}])
    return {}


def rate_limited():
    c = client(KEYS["rpm"], max_retries=0)
    seen = []
    for i in range(4):
        try:
            c.chat.completions.create(model="gpt-load", messages=[{"role": "user", "content": MARK + " rpm %d" % i}])
            seen.append(200)
        except openai.RateLimitError as e:
            results["rate_limited_error"] = err(e)
            seen.append(429)
    return {"statuses": seen}


def timeout_call():
    client(KEYS["main"], max_retries=0, timeout=1.5).chat.completions.create(
        model="gpt-load", messages=[{"role": "user", "content": MARK + " SLOWCALL"}],
        extra_headers={"X-Request-ID": MARK + "-timeout"})
    return {}


def retried_503():
    client(KEYS["retry"], max_retries=2).chat.completions.create(
        model="gpt-load", messages=[{"role": "user", "content": MARK + " ALWAYS503"}])
    return {}


case("sync", sync_call)
case("stream", stream_call)
case("bad_key", bad_key)
case("denied_model", denied_model)
case("provider_400", provider_400)
case("rate_limited", rate_limited)
case("timeout", timeout_call)
case("retried_503", retried_503)
json.dump(results, open(OUT, "w"), indent=1)
