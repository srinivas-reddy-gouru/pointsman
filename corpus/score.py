#!/usr/bin/env python3
"""
Score a gateway run against chat_corpus_3000.jsonl.

Expects a results JSONL, one line per request, each line:
  {"id": "...", "provider": "deepseek", "status": 200, "latency_ms": 812,
   "ttft_ms": 210,                      # streamed requests only, else null
   "response": { ...OpenAI chat.completion object... },
   "error": null}

For streamed requests, reassemble the deltas into a normal chat.completion
object before writing it here, so both paths score identically. That
reassembly is itself the streaming correctness test: if the concatenated
deltas do not equal the non-streamed answer for the same prompt, you have a
translation bug, not a model difference.

Usage:  python3 score.py chat_corpus_3000.jsonl results.jsonl
"""
import json, re, sys, subprocess, tempfile, os
from collections import defaultdict

FINISH_REASONS = {"stop", "length", "tool_calls", "content_filter", "function_call"}

# Providers whose reasoning tokens sit OUTSIDE completion_tokens and are folded
# into total_tokens, so prompt + completion does not sum to total. Verified live
# 2026-08-23 against three vendors: DeepSeek and Kimi include reasoning INSIDE
# completion_tokens (their sums check out); Grok excludes it.
#
# This is not forgiveness. A gap here is reported as REASONING_GAP with its size,
# because the same asymmetry is a live cost undercount in the gateway: cost
# computed from prompt and completion alone missed 139 of 334 tokens on one
# measured Grok request, 41 percent. Two of three vendors sum correctly, which
# is why "included" is the right default and this set holds the exception.
REASONING_OUTSIDE_COMPLETION = {"grok"}


# ---------------------------------------------------------------- envelope
def check_envelope(resp, provider=None):
    """Structural conformance. Returns list of violation strings."""
    v = []
    if not isinstance(resp, dict):
        return ["response is not an object"]
    for field, typ in (("id", str), ("object", str), ("created", int),
                       ("model", str), ("choices", list)):
        if field not in resp:
            v.append(f"missing {field}")
        elif not isinstance(resp[field], typ):
            v.append(f"{field} has type {type(resp[field]).__name__}, expected {typ.__name__}")
    if resp.get("object") not in (None, "chat.completion"):
        v.append(f"object is {resp['object']!r}, expected 'chat.completion'")

    choices = resp.get("choices") or []
    if not choices:
        v.append("choices is empty")
    for i, ch in enumerate(choices):
        if ch.get("index") != i:
            v.append(f"choices[{i}].index is {ch.get('index')!r}")
        fr = ch.get("finish_reason")
        if fr not in FINISH_REASONS:
            v.append(f"choices[{i}].finish_reason is {fr!r} (leaked provider value?)")
        msg = ch.get("message")
        if not isinstance(msg, dict):
            v.append(f"choices[{i}].message missing")
        else:
            if msg.get("role") != "assistant":
                v.append(f"choices[{i}].message.role is {msg.get('role')!r}")
            if msg.get("content") is None and not msg.get("tool_calls"):
                v.append(f"choices[{i}] has neither content nor tool_calls")

    u = resp.get("usage")
    if not isinstance(u, dict):
        v.append("usage missing")
    else:
        p, c, t = u.get("prompt_tokens"), u.get("completion_tokens"), u.get("total_tokens")
        if not all(isinstance(x, int) for x in (p, c, t)):
            v.append("usage fields not all integers")
        else:
            if p <= 0:
                v.append("prompt_tokens is zero (dropped provider counts?)")
            if c <= 0:
                v.append("completion_tokens is zero")
            if p + c != t and provider not in REASONING_OUTSIDE_COMPLETION:
                v.append(f"usage inconsistent: {p}+{c} != {t}")
            elif p + c != t:
                # Known vendor asymmetry, not a defect. Counted so the gap stays
                # visible rather than being silently forgiven.
                v.append(f"REASONING_GAP: {p}+{c} != {t} (diff {t - p - c})")
    return v


def text_of(resp):
    try:
        return resp["choices"][0]["message"].get("content") or ""
    except Exception:
        return ""


def is_empty_stream_shell(resp):
    """The PRE-FIX aggregator's shape for a mid-stream error: run.py used to
    flatten a stream containing only an in-band  data: {"error": ...}  event
    (no [DONE], per the OpenAI streaming contract) into an empty completion -
    no id, empty content, finish_reason None, no usage. The gateway behaved
    correctly; nothing was delivered. That is a FAILURE, not a conformance
    violation, and results files written before run.py recorded stream errors
    explicitly still contain this shape - this detector reclassifies them
    without a re-run. New files carry stream_error and never reach here."""
    if not isinstance(resp, dict) or "id" in resp or resp.get("usage") is not None:
        return False
    ch = (resp.get("choices") or [{}])[0]
    msg = ch.get("message") or {}
    return (not msg.get("content") and not msg.get("tool_calls")
            and ch.get("finish_reason") is None)


# ---------------------------------------------------------------- graders
NUM = re.compile(r"-?\d[\d,]*\.?\d*")


def grade_numeric(text, expected):
    m = re.search(r"####\s*(-?[\d,]+\.?\d*)", text)
    got = m.group(1) if m else (NUM.findall(text) or [None])[-1]
    if got is None:
        return False
    norm = lambda s: str(float(str(s).replace(",", "").rstrip(".")))
    try:
        return norm(got) == norm(expected)
    except ValueError:
        return False


def grade_letter(text, expected):
    s = text.strip()
    m = re.match(r"\s*\(?([A-D])\b", s) or re.search(r"\b(?:answer|is)\D{0,10}\(?([A-D])\)?\b", s, re.I)
    return bool(m) and m.group(1).upper() == expected.upper()


def grade_python(text, check):
    m = re.search(r"```(?:python)?\s*(.*?)```", text, re.S)
    code = m.group(1) if m else text
    script = "\n".join([code, check.get("setup", "") or ""] + check["asserts"])
    with tempfile.NamedTemporaryFile("w", suffix=".py", delete=False) as fh:
        fh.write(script)
        path = fh.name
    try:
        r = subprocess.run([sys.executable, path], capture_output=True, timeout=10)
        return r.returncode == 0
    except Exception:
        return False
    finally:
        os.unlink(path)


GRADERS = {
    "numeric_exact": lambda t, c: grade_numeric(t, c["expected"]),
    "letter_exact":  lambda t, c: grade_letter(t, c["expected"]),
    "python_asserts": grade_python,
}


# ---------------------------------------------------------------- main
def main(corpus_path, results_path, run_code=True):
    corpus = {json.loads(l)["id"]: json.loads(l) for l in open(corpus_path)}
    stats = defaultdict(lambda: defaultdict(float))
    violations = defaultdict(list)
    seen = set()

    for line in open(results_path):
        res = json.loads(line)
        rec = corpus.get(res["id"])
        if rec is None:
            continue
        seen.add(res["id"])
        prov = res.get("provider", "unknown")
        suite = rec["suite"]
        for key in (prov, f"{prov}|{suite}", "ALL"):
            s = stats[key]
            s["n"] += 1
            s["latency_sum"] += res.get("latency_ms") or 0
            if res.get("ttft_ms"):
                s["ttft_sum"] += res["ttft_ms"]
                s["ttft_n"] += 1

        # Failures, not conformance violations: HTTP errors, transport errors,
        # mid-stream error events (stream_error - a correctly delivered in-band
        # data: {"error": ...} on an already-committed 200), and the pre-fix
        # empty-shell shape older results files still carry. A provider failing
        # is a fact about availability; malformed measures the shape of answers
        # that ARRIVED. Conflating them made the malformed count untrustworthy.
        if (res.get("status") != 200 or res.get("error") or res.get("stream_error")
                or not res.get("response") or is_empty_stream_shell(res.get("response"))):
            for key in (prov, f"{prov}|{suite}", "ALL"):
                stats[key]["failed"] += 1
            continue

        resp = res["response"]
        v = check_envelope(resp, prov)
        if v:
            violations[prov].append((res["id"], v))
            real = [x for x in v if not x.startswith("REASONING_GAP")]
            for key in (prov, f"{prov}|{suite}", "ALL"):
                if real:
                    stats[key]["malformed"] += 1
                if len(real) != len(v):
                    stats[key]["rgap"] += 1

        check = rec["check"]
        if check["type"] == "python_asserts" and not run_code:
            continue
        try:
            ok = GRADERS[check["type"]](text_of(resp), check)
        except Exception:
            ok = False
        for key in (prov, f"{prov}|{suite}", "ALL"):
            stats[key]["graded"] += 1
            stats[key]["correct"] += 1 if ok else 0

    missing = len(corpus) - len(seen)
    print(f"corpus {len(corpus)}  scored {len(seen)}  missing {missing}\n")
    hdr = f"{'key':28s} {'n':>6s} {'fail':>6s} {'malf':>6s} {'rgap':>6s} {'acc':>7s} {'lat_ms':>8s} {'ttft':>7s}"
    print(hdr)
    print("-" * len(hdr))
    for key in sorted(stats, key=lambda k: (k == "ALL", str(k))):
        s = stats[key]
        acc = s["correct"] / s["graded"] if s["graded"] else 0
        lat = s["latency_sum"] / s["n"] if s["n"] else 0
        ttft = s["ttft_sum"] / s["ttft_n"] if s["ttft_n"] else 0
        print(f"{key:28s} {int(s['n']):6d} {int(s['failed']):6d} {int(s['malformed']):6d} "
              f"{int(s['rgap']):6d} {acc:6.1%} {lat:8.0f} {ttft:7.0f}")

    if violations:
        print("\nconformance violations (first 3 per provider):")
        for prov, items in violations.items():
            print(f"\n  {prov}: {len(items)} responses")
            for rid, v in items[:3]:
                print(f"    {rid}: {'; '.join(v)}")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2], run_code="--no-exec" not in sys.argv)
