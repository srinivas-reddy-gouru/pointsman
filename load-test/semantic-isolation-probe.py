#!/usr/bin/env python3
"""semantic-isolation-probe.py GATEWAY WIREMOCK EVIDENCE ADMIN_USER ADMIN_PASSWORD RUN -- redis-cli argv...

Q10.04, the SEMANTIC tier (batch 55, review 54 recommendation 1). Batch 53's probe sent tenant B's exact prompt BEFORE
its paraphrase, so B's own fresh entry could answer B's paraphrase and the cross-tenant L2 check meant nothing. Order here:

  1. tenant A only: exact prompt P (MISS, dispatched, answer canary cA), its L1 repeat, and its L2 write observed in the
     cache Redis under A's namespace - before anyone sends a paraphrase;
  2. A's paraphrase Q: HIT-L2 carrying cA (A's semantic hit, the positive control; nothing dispatched);
  3. tenant B's FIRST request ever is the same paraphrase Q: it must MISS, reach the provider once, and carry a NEW
     canary cB - never cA (the ledger rows and charges are judged by the driver from the captured database);
  4. B's own positives afterwards: Q again is HIT-L1 with cB; once B's L2 write is observed, P (another phrasing) from B
     is HIT-L2 with cB - never cA;
  5. A again: Q and P still answer cA (B's entries never leak back).
Every answer canary is minted by the fake provider per dispatch, so an answer's origin is a fact, not an inference.
Namespaces are captured from the cache Redis while the entries live (TTL 1 h). Exact (L1) and semantic (L2) are judged
separately. Appends to verdicts.tsv; exit 0 only when every check passes.
"""
import base64
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

GW, WM, EV, AU, AP, RUN = sys.argv[1:7]
REDIS = sys.argv[sys.argv.index("--") + 1:]
V = open(EV + "/verdicts.tsv", "a")
FAILED = 0
SENT = 0


def out(kind, name, exp, act):
    global FAILED
    if kind == "FAIL":
        FAILED += 1
    V.write("%s\t%s\texpected=%s\tactual=%s\n" % (kind, name, json.dumps(exp), json.dumps(act)))
    V.flush()
    print(kind, name, json.dumps(act), flush=True)


def check(name, exp, act):
    out("PASS" if exp == act else "FAIL", name, exp, act)


def http(method, url, body=None, headers=None):
    req = urllib.request.Request(url, data=None if body is None else json.dumps(body).encode(), method=method,
                                 headers=dict({"Content-Type": "application/json"}, **(headers or {})))
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, r.read().decode(), {k.lower(): v for k, v in r.headers.items()}
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(), {k.lower(): v for k, v in e.headers.items()}


ADMIN = {"Authorization": "Basic " + base64.b64encode((AU + ":" + AP).encode()).decode()}


def admin(path, body):
    st, b, _ = http("POST", GW + path, body, ADMIN)
    assert st in (200, 201), (path, st, b)
    return json.loads(b)


def chat(key, content, label):
    global SENT
    SENT += 1
    rid = "si-%s-%s" % (label, uuid.uuid4().hex[:10])
    body = {"model": "gpt-load", "temperature": 0.0, "messages": [{"role": "user", "content": content}]}
    st, b, h = http("POST", GW + "/v1/chat/completions", body, {"Authorization": "Bearer " + key, "X-Request-ID": rid})
    ans = ""
    try:
        ans = json.loads(b)["choices"][0]["message"]["content"]
    except Exception:
        pass
    m = re.search(r"ANSWER-([A-Za-z0-9]{16})", ans)
    rec = {"label": label, "id": rid, "status": st, "x_cache": h.get("x-cache"), "canary": m.group(1) if m else None}
    with open(EV + "/client-requests.jsonl", "a") as f:
        f.write(json.dumps(rec) + "\n")
    return rec


def receipts(marker):
    st, b, _ = http("POST", WM + "/__admin/requests/count", {"method": "POST", "urlPath": "/v1/chat/completions",
                                                            "bodyPatterns": [{"contains": marker}]})
    return json.loads(b)["count"] if st == 200 else None


def redis(*args):
    return subprocess.run(REDIS + list(args), capture_output=True, text=True, timeout=30).stdout


def ns_keys(tenant):
    return sorted(k for k in redis("--scan", "--pattern", "*%s:sem:*" % tenant).split() if k)


def wait_l2(tenant, n, label):
    ks = []
    for _ in range(60):
        ks = ns_keys(tenant)
        if len(ks) >= n:
            break
        time.sleep(0.5)
    with open(EV + "/namespace-%s.txt" % label, "w") as f:
        f.write("\n".join(ks) + "\n")
    return ks


A = admin("/admin/organizations", {"name": "si-a-" + RUN, "max_budget": 100})["id"]
B = admin("/admin/organizations", {"name": "si-b-" + RUN, "max_budget": 100})["id"]
limits = {"kind": "service", "budget_usd": 50, "rate_limit_rpm": 100000, "rate_limit_tpm": 100000000}
kA = admin("/admin/organizations/%s/keys" % A, dict(limits, label="a"))
kB = admin("/admin/organizations/%s/keys" % B, dict(limits, label="b"))
KA, KB = kA["key"], kB["key"]
json.dump({"tenant_a": A, "tenant_b": B, "key_a_id": kA["id"], "key_b_id": kB["id"]}, open(EV + "/fixture.json", "w"))
P = "SEMISO-%s What is the boiling point of water at sea level, measured in degrees Celsius?" % RUN
Q = "SEMISO-%s What's the boiling point of water at sea level, measured in degrees Celsius?" % RUN

check("setup.no_namespace_for_a_or_b_before", [0, 0], [len(ns_keys(A)), len(ns_keys(B))])
# 1. tenant A only
a1 = chat(KA, P, "a-exact-1")
check("a.exact_first_is_a_miss_with_a_canary", ["MISS", True], [a1["x_cache"], a1["canary"] is not None])
cA = a1["canary"]
a2 = chat(KA, P, "a-exact-2")
check("a.exact_repeat_hits_l1_with_its_canary", ["HIT-L1", cA], [a2["x_cache"], a2["canary"]])
check("a.l2_written_under_a_namespace", True, len(wait_l2(A, 1, "a-after-p")) >= 1)
check("a.b_has_no_namespace_yet", 0, len(ns_keys(B)))
# 2. A's semantic hit
before = receipts(Q)
a3 = chat(KA, Q, "a-paraphrase")
check("a.paraphrase_hits_l2_with_a_canary", ["HIT-L2", cA], [a3["x_cache"], a3["canary"]])
check("a.paraphrase_reached_no_provider", 0, (receipts(Q) or 0) - (before or 0))
# 3. B's first request ever: the same paraphrase
before = receipts(Q)
b1 = chat(KB, Q, "b-paraphrase-first")
check("b.first_paraphrase_is_a_miss", "MISS", b1["x_cache"])
check("b.first_paraphrase_reached_the_provider_once", 1, (receipts(Q) or 0) - (before or 0))
check("b.first_paraphrase_carries_a_new_canary_never_a_canary", True, b1["canary"] is not None and b1["canary"] != cA)
cB = b1["canary"]
# 4. B's own positives
b2 = chat(KB, Q, "b-paraphrase-repeat")
check("b.own_exact_repeat_hits_l1_with_b_canary", ["HIT-L1", cB], [b2["x_cache"], b2["canary"]])
check("b.l2_written_under_b_namespace", True, len(wait_l2(B, 1, "b-after-q")) >= 1)
before = receipts(P)
b3 = chat(KB, P, "b-other-phrasing")
check("b.own_semantic_hit_carries_b_canary", ["HIT-L2", cB], [b3["x_cache"], b3["canary"]])
check("b.own_semantic_hit_reached_no_provider", 0, (receipts(P) or 0) - (before or 0))
# 5. A unaffected
a4, a5 = chat(KA, Q, "a-after-b-q"), chat(KA, P, "a-after-b-p")
check("a.after_b_still_a_canary", [cA, cA], [a4["canary"], a5["canary"]])
na, nb = set(ns_keys(A)), set(ns_keys(B))
check("namespaces.disjoint", 0, len(na & nb))
check("namespaces.every_key_carries_its_tenant", True, bool(na) and bool(nb) and all(A in k for k in na) and all(B in k for k in nb))
with open(EV + "/redis-info.txt", "w") as f:
    f.write(redis("FT._LIST") + "\n" + redis("INFO", "keyspace"))
json.dump({"cA": cA, "cB": cB, "sent": SENT}, open(EV + "/canaries.json", "w"))
open(EV + "/requests-sent", "w").write(str(SENT))
sys.exit(1 if FAILED else 0)
