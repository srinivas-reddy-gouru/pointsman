#!/usr/bin/env python3
"""token-corpus.py - the deterministic token corpus for Q09.09 / Q09.10 on the v1 exact-tokenizer profile.

Subcommands (pure ones need nothing but Python 3.9+):
  emit-strings                 every string the gateway's tokenizer formula counts, "<case>\\t<idx>\\t<base64>" lines
  freeze  < counts             the frozen expectation (token-corpus.expected.json) from TokenCorpusCount.java's output
  verify-frozen [FROZEN]       exit 0 when the corpus generated here is byte-identical to the frozen one
  run     GATEWAY WIREMOCK KEY_FILE EVIDENCE    send the corpus (probe; run-token-corpus-probe.sh calls it)
  judge   WIREMOCK EVIDENCE    verdict lines from clients.csv, the WireMock journal and the ledger exports

THE GATEWAY'S COUNT (TokenEstimator.countWith, tokenizer mode, jtokkit countTokensOrdinary):
  3 + sum over messages of (3 + n(role) + n(content) + n(name) + n(tool_call_id) + sum over tool_calls of
  (n(function.name) + n(function.arguments)))  + n(CacheIdentity.encode(tools, tool_choice)) when tools are declared.
The tools term is the gateway's own canonical JSON and is not reproduced here: the tool case's frozen number covers the
messages only and is judged as a lower bound.

THE MEASUREMENT (no tokenizer needed on the probe host): a request WITHOUT max_tokens gets an outbound cap the gateway
derives from its own count (ModelRouter.effectiveRequest -> ContextFit.outputCap): min(assumed 4096, window - count).
On a model whose window is below count + 4096 the cap the provider receives is window - count, so the gateway's
admission count is read off WireMock's journal as window - max_tokens. That number is compared EXACTLY with the frozen
jtokkit count, and the boundary cases are built from it (ContextFit: prompt + max_tokens <= window is admitted)."""
import base64, csv, hashlib, json, os, sys, time, urllib.error, urllib.request
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
FROZEN = os.path.join(HERE, "token-corpus.expected.json")
PRIMING = 3          # TokenEstimator.ESTIMATED_CHAT_FRAMING_TOKENS, once per request
PER_MESSAGE = 3      # the same constant, once per message
ASSUMED_OUTPUT = 4096   # pointsman.ratelimit.tpm.default-output-estimate default; a cap equal to it is not a measurement
SMALL_W, LARGE_W = 4096, 8192
SMALL_MODEL, LARGE_MODEL = "gpt-load-4k", "gpt-load"
CALL_COST = Decimal("0.000035")   # stub usage 25 in / 50 out at 0.0002 / 0.0006 per 1k (run-shutdown-drill.sh)
STUB_USAGE = ("25", "50")
# the units the boundary construction adds, one user message each: 3 + n("user") + n(content)
UNIT_MESSAGES = {"u5": "a", "u6": "a b"}


# ------------------------------------------------------------------------------------------------------------ corpus
def _lcg(seed):
    x = seed
    while True:
        x = (x * 6364136223846793005 + 1442695040888963407) % (1 << 64)
        yield x >> 33


PY_SNIPPET = '''def window_{i}(items, size={k}):
    """Yield successive windows of `size` items; the last one may be short."""
    buf = []
    for item in items:
        buf.append(item)
        if len(buf) == size:
            yield tuple(buf)
            buf.clear()
    if buf:
        yield tuple(buf)


class Ledger{i}:
    def __init__(self):
        self.rows = {{}}

    def charge(self, key, micros):
        if micros < 0:
            raise ValueError("negative charge %d" % micros)
        self.rows[key] = self.rows.get(key, 0) + micros
        return self.rows[key]

'''

JAVA_SNIPPET = '''public final class Settlement{i} {{
    private final Map<UUID, Long> owed = new ConcurrentHashMap<>();

    /** Applies one charge exactly once; a replay of the same id is a no-op. */
    public boolean apply(UUID id, long micros) {{
        if (micros < 0) throw new IllegalArgumentException("negative: " + micros);
        return owed.putIfAbsent(id, micros) == null;
    }}

    public long total() {{
        long sum = 0;
        for (long v : owed.values()) sum = Math.addExact(sum, v);
        return sum;
    }}
}}

'''

GO_SNIPPET = '''func Shard{i}(keys []string, n int) map[int][]string {{
\tout := make(map[int][]string, n)
\tfor _, k := range keys {{
\t\th := fnv.New32a()
\t\t_, _ = h.Write([]byte(k))
\t\tidx := int(h.Sum32()) % n
\t\tout[idx] = append(out[idx], k)
\t}}
\treturn out
}}

'''

RUST_SNIPPET = '''pub fn checksum_{i}(data: &[u8]) -> u32 {{
    let mut a: u32 = 1;
    let mut b: u32 = 0;
    for &byte in data.iter() {{
        a = (a + byte as u32) % 65521;
        b = (b + a) % 65521;
    }}
    (b << 16) | a
}}

#[cfg(test)]
mod tests_{i} {{
    #[test]
    fn empty_is_one() {{ assert_eq!(super::checksum_{i}(&[]), 1); }}
}}

'''

JS_MIN = ('function r{i}(t,e){{if(!t)return[];var n=[],o=0;for(;o<t.length;o+=e)n.push(t.slice(o,o+e));'
          'return n}}var q{i}={{a:1,b:[2,3],c:{{d:"x{i}"}}}};')

CJK = ("网关在把请求转发给上游之前，会先用模型声明的编码统计提示词的令牌数，再与上下文窗口比较。"
       "如果输入加上预留的输出超过窗口，请求会在调用提供方之前被拒绝，不会产生费用。"
       "日本語の文章も混ぜます。トークン数は文字数と一致しないため、推定ではなく実際に数える必要があります。")
ARABIC = ("تقوم البوابة بعدّ الرموز في الطلب قبل إرساله إلى المزوّد، ثم تقارن العدد بنافذة السياق المعلنة للنموذج. "
          "إذا تجاوز الإدخال مع المخرجات المحجوزة حجم النافذة، يُرفض الطلب دون أي تكلفة. ")
DEVANAGARI = ("गेटवे अनुरोध को प्रदाता तक भेजने से पहले मॉडल के घोषित एन्कोडिंग से टोकन गिनता है और उसे संदर्भ विंडो से "
              "तुलना करता है। यदि इनपुट और आरक्षित आउटपुट विंडो से बड़े हों तो अनुरोध बिना शुल्क के अस्वीकार होता है। ")
EMOJI = ("status 👍🏽 ok ✅ family 👨‍👩‍👧‍👦 flags 🇯🇵🇮🇳🇧🇷🇪🇬 keycap 1️⃣2️⃣3️⃣ weather ⛈️🌈 "
         "heart ❤️‍🔥 rainbow-flag 🏳️‍🌈 tech 🧑🏾‍💻 food 🍣🌮🥐 ")
COMBINING = ("Café résumé naïve Tiếng Việt "
             "Z͓͑͒a͔͕͖l͗͘g͙o͚ "
             "שָׁלוֹם a⃝ e̲̲ o̶ ")


def _text_case(cid, text):
    return {"id": cid, "messages": [{"role": "system", "content": "You are a careful assistant."},
                                    {"role": "user", "content": "corpus:%s\n%s" % (cid, text)}]}


def _records(n, seed):
    rnd = _lcg(seed)
    names = ["Ada", "Grace", "Linus", "Zoë", "Søren", "Łukasz", "Mei", "Ayşe", "José", "Nguyễn"]
    out = []
    for i in range(n):
        r = next(rnd)
        out.append({"id": "rec-%05d" % i, "name": names[r % len(names)], "score": (r % 10000) / 100,
                    "tags": ["t%d" % (r % 7), "t%d" % (r % 11)], "active": bool(r & 1),
                    "address": {"city": ["Lisbon", "Kraków", "Osaka", "Cairo"][r % 4], "zip": "%05d" % (r % 99999)},
                    "history": [{"at": "2026-09-%02dT%02d:00:00Z" % (1 + (r + j) % 28, (r + j) % 24),
                                 "delta": ((r >> j) % 200) - 100} for j in range(3)]})
    return out


def _nested(depth):
    node = {"leaf": "bottom", "n": depth}
    for d in range(depth):
        node = {"level": d, "child": node, "siblings": [d, str(d), None, d % 2 == 0]}
    return node


def _history(cid, turns, words):
    msgs = [{"role": "system", "content": "corpus:%s You summarise each turn in one line." % cid}]
    rnd = _lcg(len(cid) * 7919 + turns)
    vocab = ("budget reservation settles window token gateway provider ledger counter replay journal epoch fence "
             "breaker cooldown ladder rung model alias tier route cache tenant key quota").split()
    for t in range(turns):
        u = " ".join(vocab[next(rnd) % len(vocab)] for _ in range(words))
        a = " ".join(vocab[next(rnd) % len(vocab)] for _ in range(words + 5))
        msgs.append({"role": "user", "content": "Turn %d: %s?" % (t + 1, u)})
        msgs.append({"role": "assistant", "content": "Turn %d answer: %s." % (t + 1, a)})
    msgs.append({"role": "user", "content": "Now summarise turns 1 to %d in one paragraph." % turns})
    return {"id": cid, "messages": msgs}


def _tools_case(cid):
    args1 = json.dumps({"city": "Kraków", "unit": "celsius", "days": 3}, ensure_ascii=False)
    args2 = json.dumps({"query": "context window \"shared\" budget", "limit": 5})
    tools = [{"type": "function", "function": {"name": "get_forecast", "description": "Daily forecast for a city",
                                                "parameters": {"type": "object", "properties": {
                                                    "city": {"type": "string"}, "unit": {"type": "string",
                                                    "enum": ["celsius", "fahrenheit"]}, "days": {"type": "integer"}},
                                                    "required": ["city"]}}},
             {"type": "function", "function": {"name": "search_docs", "description": "Search the operator docs",
                                                "parameters": {"type": "object", "properties": {
                                                    "query": {"type": "string"}, "limit": {"type": "integer"}},
                                                    "required": ["query"]}}}]
    msgs = [{"role": "system", "content": "corpus:%s Use the tools when they help." % cid},
            {"role": "user", "content": "Forecast for Kraków, and what do the docs say about the shared window?"},
            {"role": "assistant", "content": None, "tool_calls": [
                {"id": "call_fc_1", "type": "function", "function": {"name": "get_forecast", "arguments": args1}},
                {"id": "call_sd_2", "type": "function", "function": {"name": "search_docs", "arguments": args2}}]},
            {"role": "tool", "tool_call_id": "call_fc_1",
             "content": json.dumps({"days": [{"d": 1, "max": 14.5, "min": 6}, {"d": 2, "max": 12, "min": 4.5},
                                             {"d": 3, "max": 15, "min": 7}]})},
            {"role": "tool", "tool_call_id": "call_sd_2",
             "content": json.dumps({"hits": [{"doc": "gateway-controls.md", "line": "Input plus reserved output must "
                                              "fit, and on every gate."}]})},
            {"role": "assistant", "content": "Kraków: 12-15 °C for three days. The window is shared by input and output."},
            {"role": "user", "content": "And with max_tokens 16384 on a 128k window?"}]
    return {"id": cid, "messages": msgs, "tools": tools}


def corpus():
    """The cases, in send order. Pure and deterministic: verify-frozen pins every byte."""
    cases = [
        _text_case("code-python", "".join(PY_SNIPPET.format(i=i, k=3 + i % 5) for i in range(14))),
        _text_case("code-java", "".join(JAVA_SNIPPET.format(i=i) for i in range(12))),
        _text_case("code-go-tabs", "package shard\n\nimport \"hash/fnv\"\n\n" + "".join(GO_SNIPPET.format(i=i) for i in range(16))),
        _text_case("code-rust", "".join(RUST_SNIPPET.format(i=i) for i in range(12))),
        _text_case("code-js-minified", "".join(JS_MIN.format(i=i) for i in range(40))),
        _text_case("json-pretty", json.dumps(_records(18, 11), indent=2, ensure_ascii=False)),
        _text_case("json-minified", json.dumps(_records(30, 12), separators=(",", ":"), ensure_ascii=False)),
        _text_case("json-in-string", json.dumps({"envelope": "v1", "payload": json.dumps(_records(14, 13)),
                                                 "note": "payload is JSON inside a JSON string"})),
        _text_case("json-deep", json.dumps(_nested(60), separators=(",", ":"))),
        _text_case("nonlatin-cjk", CJK * 9),
        _text_case("nonlatin-arabic", ARABIC * 9),
        _text_case("nonlatin-devanagari", DEVANAGARI * 6),
        _text_case("nonlatin-emoji", EMOJI * 12),
        _text_case("nonlatin-combining", COMBINING * 20),
        _text_case("mixed-script-code", "".join("// %s\n%s" % (CJK[:40], PY_SNIPPET.format(i=i, k=2)) + EMOJI[:30] + "\n"
                                                for i in range(6))),
        _history("history-60-turns", 60, 28),
        _tools_case("tool-call-history"),
        _text_case("near-window", "".join(PY_SNIPPET.format(i=i, k=4) for i in range(NEAR_REPEAT))
                   + "".join(JAVA_SNIPPET.format(i=i) for i in range(NEAR_JAVA))),
        _history("history-over-window", 60, 70),
    ]
    return cases


NEAR_REPEAT, NEAR_JAVA = 36, 24   # tuned with TokenCorpusCount.java: base count 8123, 68 below window - 1
OVER = {"history-over-window"}    # sent once, capless, to the 8k model: input alone exceeds the window
BASE = "near-window"              # the boundary family's prompt


def canonical(case):
    return json.dumps(case, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def counted_strings(case):
    """The strings TokenEstimator.countWith counts, in a fixed order (index = position)."""
    out = []
    for m in case["messages"]:
        out += [m.get("role"), m.get("content"), m.get("name"), m.get("tool_call_id")]
        for call in m.get("tool_calls") or []:
            fn = call.get("function") or {}
            out += [fn.get("name"), fn.get("arguments")]
    return out


def formula(case, counts):
    """The gateway's count from per-string counts (index -> tokens); tools excluded (see module doc)."""
    total = PRIMING + PER_MESSAGE * len(case["messages"])
    for i, s in enumerate(counted_strings(case)):
        if s is not None:
            total += counts[i]
    return total


def units_case():
    return {"id": "_units", "messages": [{"role": "user", "content": UNIT_MESSAGES["u5"]},
                                         {"role": "user", "content": UNIT_MESSAGES["u6"]}]}


def emit_strings(out=sys.stdout):
    for case in corpus() + [units_case()]:
        for i, s in enumerate(counted_strings(case)):
            if s is not None:
                out.write("%s\t%d\t%s\n" % (case["id"], i, base64.b64encode(s.encode("utf-8")).decode()))


def freeze(lines):
    counts = {}
    for line in lines:
        if line.strip():
            cid, idx, n = line.rstrip("\n").split("\t")
            counts.setdefault(cid, {})[int(idx)] = int(n)
    u = counts["_units"]   # [user, a, user, a b] at indexes 0,1,4,5
    units = {"u5": PER_MESSAGE + u[0] + u[1], "u6": PER_MESSAGE + u[4] + u[5]}
    cases = {}
    for case in corpus():
        n = formula(case, counts[case["id"]])
        cases[case["id"]] = {"sha256": hashlib.sha256(canonical(case)).hexdigest(), "admission_tokens": n,
                             "tools_excluded": bool(case.get("tools"))}
    return {"version": 1, "encoding": "cl100k_base", "library": "jtokkit 1.1.0 countTokensOrdinary",
            "formula": "3 + sum(3 + role + content + name + tool_call_id + tool_call name/arguments); tools excluded",
            "units": units, "cases": cases}


def verify_frozen(path=FROZEN):
    frozen = _json(path)
    bad = []
    for case in corpus():
        f = frozen["cases"].get(case["id"])
        if not f or f["sha256"] != hashlib.sha256(canonical(case)).hexdigest():
            bad.append(case["id"])
    extra = set(frozen["cases"]) - {c["id"] for c in corpus()}
    return bad + sorted(extra)


def measure_model(n):
    """The model whose window turns a capless request's outbound cap into the count: window - n < ASSUMED_OUTPUT."""
    return (SMALL_MODEL, SMALL_W) if n < SMALL_W - 64 else (LARGE_MODEL, LARGE_W)


def split_units(d):
    """d = 5a + 6b with a, b >= 0, the fewest messages; None when impossible (d < 20 may be)."""
    for b in range(0, 5):
        rest = d - 6 * b
        if rest >= 0 and rest % 5 == 0:
            return rest // 5, b
    return None


def boundary_plan(c_base, window=LARGE_W):
    """The boundary family from the gateway's measured count of BASE. ContextFit: prompt + max_tokens <= window."""
    plan = [("b-at-window", {"max_tokens": window - c_base}, 200),
            ("b-over-by-one", {"max_tokens": window - c_base + 1}, 422),
            ("b-under-by-one", {"max_tokens": window - c_base - 1}, 200)]
    split = split_units(window - 1 - c_base)
    if split is None or window - c_base - 1 < 1:
        return plan, None
    a, b = split
    extra = [{"role": "user", "content": UNIT_MESSAGES["u5"]}] * a + [{"role": "user", "content": UNIT_MESSAGES["u6"]}] * b
    plan += [("x-capless-w-minus-1", {"extra": extra}, 200),
             ("x-max1-fills-window", {"extra": extra, "max_tokens": 1}, 200),
             ("x-max2-over-by-one", {"extra": extra, "max_tokens": 2}, 422),
             ("y-input-over-window", {"extra": extra + [{"role": "user", "content": UNIT_MESSAGES["u6"]}]}, 400)]
    return plan, (a, b)


# ------------------------------------------------------------------------------------------------------------ probe
def http(method, url, body=None, headers=None, timeout=60):
    data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, method=method, data=data)
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read(), {k.lower(): v for k, v in r.headers.items()}
    except urllib.error.HTTPError as e:
        return e.code, e.read(), {k.lower(): v for k, v in e.headers.items()}
    except Exception as e:   # transport failure: recorded as 000, never a pass
        return 0, str(e).encode(), {}


CLIENT_COLS = ["phase", "id", "model", "start_ms", "end_ms", "status", "code", "gid", "missing", "case", "max_tokens"]


class Client:
    def __init__(self, gw, key, evidence):
        self.gw, self.key, self.path = gw, key, os.path.join(evidence, "clients.csv")

    def send(self, phase, cid, case_id, model, messages, tools=None, max_tokens=None):
        body = {"model": model, "messages": messages}
        if tools:
            body["tools"] = tools
        if max_tokens is not None:
            body["max_tokens"] = max_tokens
        s = int(time.time() * 1000)
        st, raw, hd = http("POST", self.gw + "/v1/chat/completions", body, {
            "Authorization": "Bearer " + self.key, "X-Cache-Control": "no-cache", "X-Request-ID": cid})
        e = int(time.time() * 1000)
        try:
            code = (json.loads(raw).get("error") or {}).get("code") or "none"
        except Exception:
            code = "none"
        row = [phase, cid, model, s, e, st or "000", code, hd.get("x-pointsman-request-id", "none"),
               hd.get("x-missing-capability", "none").replace(",", ";"), case_id,
               "none" if max_tokens is None else max_tokens]
        with open(self.path, "a") as f:   # one line per attempt, written at once: the population is counted from it
            f.write(",".join(str(x) for x in row) + "\n")
        return st, hd


def newest_journal_body(wm):
    st, raw, _ = http("GET", wm + "/__admin/requests?limit=1")
    reqs = json.loads(raw).get("requests", []) if st == 200 else []
    return json.loads(reqs[0]["request"]["body"]) if reqs else None


def run(gw, wm, key_file, ev):
    key = _lines(key_file)[0].strip()
    frozen = _json(FROZEN)["cases"]
    client = Client(gw, key, ev)
    log = open(os.path.join(ev, "run.log"), "a", buffering=1)
    for i in range(1, 11):   # the first request on a new budget tag may get the transient 503 budget_recovering (D3-4)
        st, _ = client.send("warm", "tc-warm-%d" % i, "warm", SMALL_MODEL, [{"role": "user", "content": "warm %d" % i}],
                            max_tokens=16)
        if st == 200:
            break
        time.sleep(1)
    cases = corpus()
    c_base = None
    for case in cases:
        cid = case["id"]
        if cid in OVER:
            client.send("over", "tc-%s" % cid, cid, LARGE_MODEL, case["messages"], case.get("tools"))
            continue
        model, window = measure_model(frozen[cid]["admission_tokens"])
        st, _ = client.send("measure", "tc-%s" % cid, cid, model, case["messages"], case.get("tools"))
        if cid == BASE and st == 200:
            sent = (newest_journal_body(wm) or {}).get("max_tokens")
            if isinstance(sent, int) and sent < ASSUMED_OUTPUT:
                c_base = window - sent
    log.write("base measured: %s\n" % c_base)
    if c_base is None:
        log.write("boundary family NOT RUN: the base case was not measured\n")
        return
    base = next(c for c in cases if c["id"] == BASE)
    plan, split = boundary_plan(c_base)
    log.write("boundary units (5-token, 6-token messages): %s\n" % (split,))
    with open(os.path.join(ev, "boundary-plan.json"), "w") as f:
        json.dump({"c_base": c_base, "split": split, "plan": [[n, {k: v for k, v in p.items() if k != "extra"}, e]
                                                               for n, p, e in plan]}, f, indent=1)
    for name, p, _ in plan:
        client.send("boundary", "tc-%s" % name, name, LARGE_MODEL, base["messages"] + p.get("extra", []),
                    None, p.get("max_tokens"))


# ------------------------------------------------------------------------------------------------------------ judge
def _lines(path):
    with open(path, encoding="utf-8") as f:
        return f.read().splitlines()


def _rows(path):
    return list(csv.DictReader(_lines(path)))


def _json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def text_of(message):
    """A message's text: a string content as is, a parts array joined; empty for a tool-calls-only turn."""
    c = message.get("content")
    if isinstance(c, list):
        return "".join(p.get("text", "") for p in c if isinstance(p, dict))
    return c if isinstance(c, str) else ""


def judge(wm, ev):
    fc = _json(FROZEN)["cases"]
    lines = []

    def out(kind, name, exp, act):
        lines.append("%s\t%s\texpected=%s\tactual=%s" % (kind, name, exp, act))

    def check(name, exp, act):
        out("PASS" if str(exp) == str(act) else "FAIL", name, exp, act)

    def observed(name, val):
        lines.append("OBSERVED\t%s\t%s" % (name, val))

    clients = [dict(zip(CLIENT_COLS, l.split(","))) for l in _lines(os.path.join(ev, "clients.csv")) if l.strip()]
    usage = _rows(os.path.join(ev, "usage-events.csv"))
    disp = _rows(os.path.join(ev, "provider-dispatches.csv"))
    st, raw, _ = http("GET", wm + "/__admin/requests?limit=100000")
    journal = json.loads(raw).get("requests", []) if st == 200 else []
    by_dispatch, proj = {}, []
    for r in journal:
        q = r.get("request", {})
        h = {k.lower(): (v[0] if isinstance(v, list) else v) for k, v in (q.get("headers") or {}).items()}
        did = h.get("x-pointsman-dispatch-id", "none")
        try:   # the raw bytes when WireMock offers them, so the UTF-8 comparison is not WireMock's decoding
            raw_body = base64.b64decode(q["bodyAsBase64"]).decode("utf-8") if q.get("bodyAsBase64") else q.get("body")
            body = json.loads(raw_body or "{}")
        except (ValueError, UnicodeDecodeError):
            body = {}
        by_dispatch.setdefault(did, []).append(body)
        proj.append([q.get("loggedDate", ""), did, body.get("model"), body.get("max_tokens"), len(body.get("messages") or [])])
    with open(os.path.join(ev, "provider-journal.csv"), "w") as f:   # projection: no headers, no bodies
        f.write("logged_ms,dispatch_id,model,max_tokens,messages\n")
        for p in proj:
            f.write(",".join(str(x) for x in p) + "\n")
    u_by, d_by = {}, {}
    for u in usage:
        u_by.setdefault(u["client_request_id"], []).append(u)
    for d in disp:
        d_by.setdefault(d["request_id"], []).append(d)

    def sent_bodies(c):
        return [b for d in d_by.get(c["gid"], []) for b in by_dispatch.get(d["dispatch_id"], [])]

    cases = {c["id"]: c for c in corpus()}
    served = [c for c in clients if c["status"] == "200"]
    for c in [c for c in clients if c["phase"] == "measure"]:
        cid = c["case"]
        case, f = cases[cid], fc[cid]
        p = "case.%s." % cid
        check(p + "status_200", 200, c["status"])
        bodies = sent_bodies(c)
        check(p + "exactly_one_provider_request", 1, len(bodies))
        if len(bodies) != 1:
            continue
        b = bodies[0]
        window = SMALL_W if c["model"] == SMALL_MODEL else LARGE_W
        mt = b.get("max_tokens")
        check(p + "outbound_cap_is_a_measurement", 1, int(isinstance(mt, int) and 0 < mt < ASSUMED_OUTPUT))
        if isinstance(mt, int):
            measured = window - mt
            if f["tools_excluded"]:
                check(p + "admission_count_exceeds_messages_only_count", 1, int(measured > f["admission_tokens"]))
                observed(p + "tool_definition_tokens", measured - f["admission_tokens"])
            else:
                check(p + "admission_count_equals_jtokkit_formula", f["admission_tokens"], measured)
        sent = [(m.get("role"), text_of(m)) for m in case["messages"] if text_of(m)]
        got = [(m.get("role"), text_of(m)) for m in b.get("messages") or [] if text_of(m)]
        check(p + "text_reached_provider_byte_identical", 1, int(sent == got))
        if f["tools_excluded"]:
            check(p + "tools_and_tool_calls_forwarded", 1, int(len(b.get("tools") or []) == len(case["tools"]) and any(
                m.get("tool_calls") for m in b.get("messages") or [])))
        rows = u_by.get(c["id"], [])
        check(p + "one_ledger_row", 1, len(rows))
        if len(rows) == 1:
            # the ledger records the PROVIDER's usage (the stub's fixed 25/50), not the admission count: comparable
            # only as "the ledger carries what the provider reported", stated in the README
            check(p + "ledger_usage_is_provider_reported", "%s/%s" % STUB_USAGE,
                  "%s/%s" % (rows[0]["prompt_tokens"], rows[0]["completion_tokens"]))
            check(p + "ledger_cost_exact_" + str(CALL_COST), 1, int(Decimal(rows[0]["cost_usd"] or "0") == CALL_COST))

    try:
        plan = {n: e for n, _, e in _json(os.path.join(ev, "boundary-plan.json"))["plan"]}
    except (OSError, ValueError, KeyError):
        plan = {}
    for c in [c for c in clients if c["phase"] in ("over", "boundary")]:
        p = "%s.%s." % (c["phase"], c["case"])
        want = 400 if c["phase"] == "over" else plan.get(c["case"])
        check(p + "status", want, c["status"])
        if want == 200:
            bodies = sent_bodies(c)
            check(p + "exactly_one_provider_request", 1, len(bodies))
            if c["max_tokens"] != "none" and len(bodies) == 1:
                check(p + "caller_cap_forwarded_unchanged", c["max_tokens"], bodies[0].get("max_tokens"))
            if c["case"] == "x-capless-w-minus-1" and len(bodies) == 1:
                # additivity: base + the unit messages = window - 1, so the derived cap is exactly 1
                check(p + "derived_cap_is_one", 1, bodies[0].get("max_tokens"))
        else:
            # refused: the documented code, nothing sent, nothing charged, never a 5xx
            code = "no_capable_model_allowed" if want == 400 else "context_length_exceeded"
            check(p + "code", code, c["code"])
            if want == 400:
                check(p + "missing_capability_names_context_window", 1, int("context_window" in c["missing"]))
            check(p + "reached_no_provider", 0, len(sent_bodies(c)))
            check(p + "no_dispatch_row", 0, len(d_by.get(c["gid"], [])))
            check(p + "no_charge", 0, int(any(Decimal(u["cost_usd"] or "0") != 0 for u in u_by.get(c["id"], []))))
    if not plan:
        out("NOT_RUN", "boundary.family", "base measured", "base not measured (see run.log)")

    provider = sum(len(v) for k, v in by_dispatch.items())
    claims = [d for d in disp if d["outcome"] != "NOT_SENT"]
    check("accounting.provider_requests_equal_200s", len(served), provider)
    check("accounting.provider_requests_equal_dispatch_rows_claiming_a_send", provider, len(claims))
    check("accounting.every_provider_request_carries_a_known_dispatch_id", 0,
          sum(len(v) for k, v in by_dispatch.items() if k not in {d["dispatch_id"] for d in disp}))
    check("accounting.every_200_exactly_one_ledger_row", 0, sum(len(u_by.get(c["id"], [])) != 1 for c in served))
    ok = {c["id"] for c in served}
    check("accounting.no_charge_for_a_request_not_served", 0,
          sum(Decimal(u["cost_usd"] or "0") != 0 for u in usage if u["client_request_id"] not in ok))
    check("traffic.no_5xx_or_transport_failure", 0, sum(
        (c["status"] == "000" or int(c["status"]) >= 500) and not (c["phase"] == "warm" and c["code"] == "budget_recovering")
        for c in clients))
    observed("population", "client=%d served=%d provider=%d" % (len(clients), len(served), provider))
    return lines


def main(argv):
    cmd = argv[1] if len(argv) > 1 else ""
    if cmd == "emit-strings":
        emit_strings()
    elif cmd == "freeze":
        json.dump(freeze(sys.stdin), sys.stdout, indent=1, sort_keys=True)
        sys.stdout.write("\n")
    elif cmd == "verify-frozen":
        bad = verify_frozen(argv[2] if len(argv) > 2 else FROZEN)
        if bad:
            print("corpus differs from its frozen expectation: %s" % ", ".join(bad), file=sys.stderr)
            return 1
        print("corpus matches the frozen expectation (%d cases)" % len(corpus()))
    elif cmd == "run":
        run(*argv[2:6])
    elif cmd == "judge":
        for line in judge(argv[2], argv[3]):
            print(line)
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
