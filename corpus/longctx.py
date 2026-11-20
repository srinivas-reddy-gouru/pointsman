#!/usr/bin/env python3
"""
Long-context probe. Forty requests across four size bands, measuring what the
GATEWAY does with large inputs - not how well the models answer.

This is deliberately not a quality experiment. No feedback is posted, no
posteriors move. The questions are:

  1. Does the context filter exclude arms whose declared window is too small,
     and does the refusal say so?
  2. Does the semantic cache stay correct when the embedder truncates? MiniLM
     caps at 512 tokens; a 30k prompt is truncated long before the part that
     makes it distinct. Two documents sharing a long preamble and differing
     after it are the test.
  3. What does the token estimator get wrong at scale? It estimates before
     dispatch for budget reservation, so a 20 percent error at 30k tokens is
     6000 tokens of budget error - invisible at 200 tokens.
  4. Does memory spike? A leak will not show in forty requests, but whether
     the gateway holds one copy of a 200k prompt or five will.
  5. Does provider prompt caching fire on a repeated prefix, and do the three
     bands (uncached / cache_read / cache_write) show up in usage?

Usage:

  export POINTSMAN_KEY=pointsman_test_...
  python3 longctx.py --band 5k --model deepseek-chat
  python3 longctx.py --all                       # the full 40-request sweep

Cost control: --all sends each band only to arms whose declared window fits,
and prints an estimate before starting. Nothing runs until you confirm.
"""
import argparse, json, os, random, sys, time
from urllib import request as urlreq, error as urlerror

URL = os.environ.get("POINTSMAN_URL", "http://localhost:8080").rstrip("/")
KEY = os.environ.get("POINTSMAN_KEY")

# Declared windows, as set on the model rows. The context filter reads these:
# a prompt whose estimated tokens exceed the window excludes that arm.
WINDOWS = {
    "deepseek-chat":     65536,
    "gpt-4o-mini":      128000,
    "grok-4.3":         131072,
    "claude-sonnet-4-5": 200000,
    "kimi-k2.6":        262144,
}

# Bands are TARGET TOKENS, not characters. Roughly 4 chars per token, so the
# generator multiplies. Getting this wrong once already cost a run: with the
# bands set in chars, the largest was 50k tokens - under every declared window,
# so the context filter could never fire and the whole point was missed.
#
# Against the declared windows, these bands should exclude:
#   5k, 30k   nothing
#   100k      deepseek-chat (65k)
#   200k      deepseek-chat, gpt-4o-mini (128k), grok-4.3 (131k), and
#             claude-sonnet-4-5 is borderline at exactly 200k
BANDS = {"5k": 5_000, "30k": 30_000, "100k": 100_000, "200k": 200_000}
CHARS_PER_TOKEN = 4

NEEDLE = "The maintenance code for reactor seven is QUETZAL-4417."
NEEDLE_Q = ("What is the maintenance code for reactor seven? "
            "Answer with just the code.")

FILLER = (
    "The facility operates on a rotating maintenance schedule. Each subsystem "
    "is inspected on a cadence determined by its duty cycle and its history of "
    "faults. Technicians log every inspection against the subsystem identifier "
    "and the shift during which it occurred. Records are retained for seven "
    "years and are subject to periodic audit by the regional authority. "
    "Deviations from the schedule require sign-off from the shift supervisor "
    "and are reported in the monthly summary. "
)


def filler_to(chars, seed):
    """Deterministic filler of approximately `chars` characters."""
    rng = random.Random(seed)
    out = []
    n = 0
    para = 0
    while n < chars:
        # Vary paragraph order so two documents at the same size are not
        # byte-identical, while their opening remains identical - which is
        # the point for the embedder-truncation test.
        chunk = FILLER if para < 3 else " ".join(
            rng.sample(FILLER.split(". "), k=min(4, len(FILLER.split(". ")))))
        out.append(f"Section {para}. {chunk}")
        n += len(out[-1])
        para += 1
    return "\n\n".join(out)[:chars]


def build_prompt(band, seed=0, with_needle=True, needle_at=0.5):
    """A document of the target size with the needle planted at `needle_at`."""
    chars = BANDS[band] * CHARS_PER_TOKEN
    body = filler_to(chars, seed)
    if with_needle:
        cut = int(len(body) * needle_at)
        body = body[:cut] + "\n\n" + NEEDLE + "\n\n" + body[cut:]
    return body


def post(path, payload, extra_headers=None, timeout=300):
    headers = {"Authorization": f"Bearer {KEY}", "Content-Type": "application/json"}
    if extra_headers:
        headers.update(extra_headers)
    req = urlreq.Request(URL + path, data=json.dumps(payload).encode(),
                         method="POST", headers=headers)
    t0 = time.monotonic()
    try:
        resp = urlreq.urlopen(req, timeout=timeout)
        return resp.status, dict(resp.headers), resp.read().decode("utf-8", "replace"), \
            int((time.monotonic() - t0) * 1000)
    except urlerror.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode("utf-8", "replace"), \
            int((time.monotonic() - t0) * 1000)
    except Exception as e:
        return 0, {}, str(e), int((time.monotonic() - t0) * 1000)


def h(headers, name):
    return headers.get(name) or headers.get(name.lower())


def one(band, model, seed=0, no_cache=True, label="", needle=True):
    """Send one request and report what the gateway did with it."""
    doc = build_prompt(band, seed=seed, with_needle=needle)
    body = {"model": model, "max_tokens": 64, "messages": [
        {"role": "user", "content": doc + "\n\n" + NEEDLE_Q}]}

    status, headers, raw, ms = post(
        "/v1/chat/completions", body,
        {"X-Cache-Control": "no-cache"} if no_cache else None)

    approx_tokens = len(doc) // CHARS_PER_TOKEN
    row = {
        "band": band, "model": model, "label": label, "seed": seed,
        "approx_input_tokens": approx_tokens,
        "status": status, "latency_ms": ms,
        "served_by": h(headers, "X-Served-Provider"),
        "resolved": h(headers, "X-Resolved-Model"),
        "cache": h(headers, "X-Cache"),
        "cache_similarity": h(headers, "X-Cache-Similarity"),
        "decision_id": h(headers, "X-Decision-Id"),
    }

    if status == 200:
        try:
            j = json.loads(raw)
            row["usage"] = j.get("usage")
            text = j["choices"][0]["message"].get("content") or ""
            row["answer"] = text.strip()[:120]
            # Optional correctness check - the point is whether the model could
            # SEE the needle at this depth, not whether it is a good model.
            row["found_needle"] = "QUETZAL-4417" in text
        except Exception as e:
            row["error"] = f"unparseable: {e}"
    else:
        # A refusal is a RESULT here, not a failure: an arm whose window is too
        # small should be excluded, and the message should say which capability
        # was missing.
        try:
            row["error"] = json.loads(raw).get("error", {}).get("message", raw[:300])
        except Exception:
            row["error"] = raw[:300]
    return row


def report(rows, out):
    with open(out, "a") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")

    print(f"\n{'band':6s} {'model':20s} {'~in':>8s} {'st':>4s} "
          f"{'served':10s} {'cache':8s} {'ms':>7s}  usage / error")
    print("-" * 110)
    for r in rows:
        u = r.get("usage") or {}
        if r["status"] == 200:
            tail = (f"p={u.get('prompt_tokens')} c={u.get('completion_tokens')}"
                    f" t={u.get('total_tokens')}")
            for k in ("uncached_prompt_tokens", "cache_read_tokens", "cache_write_tokens"):
                if u.get(k) is not None:
                    tail += f" {k.replace('_tokens','').replace('_',' ')}={u[k]}"
            if r.get("found_needle") is False:
                tail += "  [needle MISSED]"
        else:
            tail = (r.get("error") or "")[:70]
        print(f"{r['band']:6s} {r['model']:20s} {r['approx_input_tokens']:8d} "
              f"{r['status']:4d} {str(r.get('served_by')):10s} "
              f"{str(r.get('cache')):8s} {r['latency_ms']:7d}  {tail}")

    # The estimator question: what the gateway thought versus what arrived.
    print()
    for r in rows:
        u = r.get("usage") or {}
        if u.get("prompt_tokens"):
            drift = (u["prompt_tokens"] - r["approx_input_tokens"]) / r["approx_input_tokens"]
            print(f"  {r['band']:6s} {r['model']:20s} "
                  f"approx {r['approx_input_tokens']:>7d} -> reported {u['prompt_tokens']:>7d}"
                  f"  ({drift:+.1%})")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--band", choices=list(BANDS))
    ap.add_argument("--model", default="deepseek-chat")
    ap.add_argument("--all", action="store_true",
                    help="the full sweep: every band to every arm whose window fits")
    ap.add_argument("--group", default=None,
                    help="also send each band to a routing group, to watch the "
                         "context filter narrow the candidate set")
    ap.add_argument("--cache-test", action="store_true",
                    help="the embedder-truncation test: two 30k documents sharing "
                         "their opening, sent WITH the cache on")
    ap.add_argument("--out", default="longctx.jsonl")
    ap.add_argument("--yes", action="store_true", help="skip the cost confirmation")
    args = ap.parse_args()

    if not KEY:
        sys.exit("set POINTSMAN_KEY")

    rows = []

    if args.cache_test:
        # Two documents, identical for their first ~4000 chars, entirely
        # different after. The embedder sees only the first 512 tokens, so if
        # the cache matches them the second answer is the first document's.
        print("cache test: two 30k documents with a shared opening, cache ON")
        a = build_prompt("30k", seed=1, with_needle=True)
        b = build_prompt("30k", seed=1, with_needle=False)[:4000] + \
            build_prompt("30k", seed=2, with_needle=False)[16000:]
        for name, doc in (("doc-A(has needle)", a), ("doc-B(no needle)", b)):
            body = {"model": args.model, "max_tokens": 64, "messages": [
                {"role": "user", "content": doc + "\n\n" + NEEDLE_Q}]}
            st, hd, raw, ms = post("/v1/chat/completions", body)
            r = {"band": "30k", "model": args.model, "label": name, "seed": 0,
                 "approx_input_tokens": len(doc)//CHARS_PER_TOKEN, "status": st, "latency_ms": ms,
                 "served_by": h(hd, "X-Served-Provider"), "cache": h(hd, "X-Cache"),
                 "cache_similarity": h(hd, "X-Cache-Similarity")}
            if st == 200:
                j = json.loads(raw)
                r["usage"] = j.get("usage")
                t = j["choices"][0]["message"].get("content") or ""
                r["answer"] = t.strip()[:120]
                r["found_needle"] = "QUETZAL-4417" in t
            rows.append(r)
            time.sleep(1)
        report(rows, args.out)
        print("\nRead this: doc-B has NO needle. If it came back with QUETZAL-4417,")
        print("the cache served doc-A's answer for a different document - which is")
        print("the embedder-truncation hazard, live.")
        return

    if args.all:
        plan = [(b, m) for b in BANDS for m, w in WINDOWS.items()
                if BANDS[b] < w * 0.9]   # 10 percent headroom for the question
        total_tokens = sum(BANDS[b] for b, _ in plan)
        print(f"plan: {len(plan)} requests, ~{total_tokens:,} input tokens total")
        for b in BANDS:
            fits = [m for m, w in WINDOWS.items() if BANDS[b] < w * 0.9]
            skip = [m for m in WINDOWS if m not in fits]
            print(f"  {b:5s} ~{BANDS[b]:>7,} tok -> {len(fits)} arms"
                  + (f"   (too small: {', '.join(skip)})" if skip else ""))
        print("\nCost lands mostly on whichever arms serve the big bands.")
        if not args.yes and input("proceed? [y/N] ").strip().lower() != "y":
            return
        for band, model in plan:
            print(f"  {band} -> {model} ...", flush=True)
            rows.append(one(band, model, label="sweep"))
            time.sleep(1)

    elif args.band:
        rows.append(one(args.band, args.model, label="single"))

    if args.group:
        # The context filter's own test: send each band to the group and see
        # which arm survives. At 200k only the widest windows remain eligible.
        print(f"\ngroup probe against '{args.group}'")
        for band in BANDS:
            rows.append(one(band, args.group, label="group"))
            time.sleep(1)

    if not rows:
        ap.print_help()
        return
    report(rows, args.out)


if __name__ == "__main__":
    main()
