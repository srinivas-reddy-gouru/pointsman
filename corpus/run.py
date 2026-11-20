#!/usr/bin/env python3
"""
Drive chat_corpus_3000.jsonl through a Pointsman gateway and write the results
file score.py expects.

Two modes, and the first is a prerequisite for reading the second.

  BAKEOFF   every request goes to one named model. Run it once per provider.
            This establishes GROUND TRUTH: which provider is actually better,
            per suite. Without it you cannot tell whether the bandit converging
            on DeepSeek is correct or merely lucky.

  BANDIT    every request goes to a routing GROUP and the gateway chooses.
            The driver reads X-Decision-Id, grades the answer inline, and posts
            the grade to /v1/feedback. That closes the loop the learner needs.

Usage:

  # ground truth, a sample per provider (cheap)
  python3 run.py --mode bakeoff --model deepseek-chat --sample 150 --out ds.jsonl
  python3 run.py --mode bakeoff --model grok-4.3      --sample 150 --out grok.jsonl
  python3 run.py --mode bakeoff --model kimi-k2.6     --sample 150 --out kimi.jsonl

  # then the bandit, full corpus
  python3 run.py --mode bandit --model test-group --out bandit.jsonl

  # score any of them
  python3 score.py chat_corpus_3000.jsonl ds.jsonl

Environment:
  POINTSMAN_URL   default http://localhost:8080
  POINTSMAN_KEY   REQUIRED - the virtual key (pointsman_test_...)

BANDIT MODE PREREQUISITE. The gateway routes by group, and groups are boot
config. Before running bandit mode, restart the gateway with the three models
in one group and the bandit strategy on it, e.g.

  SPRING_APPLICATION_JSON='{"pointsman":{"routing":{"groups":{"test-group":
    {"models":["deepseek-chat","grok-4.3","kimi-k2.6"],"strategy":"bandit"}}}}}'

then confirm a response carries X-Decision-Id before starting the full run. If
it does not, the feedback loop cannot close and the run measures nothing.
Check the exact config key against your own routing config - the shape above is
the demo's shape and may not be yours.
"""
import argparse, json, os, random, sys, time
from collections import defaultdict
from urllib import request as urlreq, error as urlerror

# One implementation of the graders, imported rather than copied. If the
# driver graded differently from the scorer, feedback and the report would
# disagree and nobody would notice.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from score import GRADERS, text_of  # noqa: E402

URL = os.environ.get("POINTSMAN_URL", "http://localhost:8080").rstrip("/")
KEY = os.environ.get("POINTSMAN_KEY")

# Suite -> X-Task-Type. THE MAPPING IS A DECISION, not a default. The gateway's
# hint vocabulary is closed (code | summarize | extract | chat | reasoning |
# knowledge) and the value becomes the bandit's sampling-key suffix, so this dict
# decides which suites share a posterior.
#
#   gsm8k     -> reasoning   The measured outlier and the whole point of the run:
#                            DeepSeek matches Grok here at 11x less cost while
#                            trailing badly elsewhere. It gets its own posterior.
#   mbpp      -> code        Natural home.
#   mmlu      -> knowledge   Broad factual recall: closed-book subject questions,
#                            answered from what the model already knows.
#   hellaswag -> chat        Commonsense continuation is generic
#                            plausible-continuation work, and chat is the
#                            catch-all for exactly that. It does NOT get its own
#                            value: one new value splits the two suites, which was
#                            the whole requirement, and a value per benchmark is
#                            what the closed vocabulary exists to prevent.
#
# THE PREVIOUS COMMENT HERE WAS WRONG, and the way it was wrong is worth keeping.
# It merged mmlu and hellaswag onto chat and defended the merge like this: "the
# measured gaps point the same direction at similar size (82.0/92.7 and
# 86.0/98.0), so a shared posterior blends two same-direction signals - it costs
# resolution between them, not correctness of the routing decision."
#
# The aggregate gaps do point the same way. But those two figures are gaps between
# DIFFERENT PAIRS of arms, and the pairwise ranking flips:
#
#     arm                    mmlu     hellaswag
#     grok-4.3               92.7%       95.3%
#     claude-sonnet-4-5      82.7%       98.0%
#
# Grok leads MMLU by 10 points over Claude; Claude leads HellaSwag by 2.7 over
# Grok. So the merge did not blend two same-direction signals, it AVERAGED AN
# INVERSION - and the averaged posterior favours the arm that is merely good at
# both and cheap and fast, which is DeepSeek. compose_ab.py reproduces it:
# --key-map run-py gives deepseek 61.3% of traffic and grok 5.8%; --key-map suite
# gives grok 19.3% and the correct MMLU leader. That is the 3000-request run's
# reported ranking inversion, and it is a key-mapping artifact rather than a
# reward-arithmetic one.
#
# The lesson, since the mistake was a plausible one and will be available again:
# a same-direction aggregate gap says nothing about whether two tasks can share a
# posterior. What shares a posterior safely is two tasks that rank the ARMS the
# same way, and only a pairwise per-suite table can show that.
#
# Without the header every request classified as chat and the bandit held ONE
# posterior across all traffic - the 3000-request finding this exists to fix.
# A suite missing from this dict raises KeyError ON PURPOSE: an unhinted suite
# would silently recreate that collapse.
TASK_TYPES = {
    "gsm8k": "reasoning",
    "mbpp": "code",
    "mmlu": "knowledge",
    "hellaswag": "chat",
}


def feedback_outcome(status):
    """Classify one /v1/feedback POST by what the gateway SAID. Acknowledged is not applied (AQ07)."""
    if status == 202:
        return "_fb_acknowledged"
    if status == 429:
        return "_fb_rate_limited"
    if status == 0:
        return "_fb_transport_error"
    return "_fb_refused"


def post(path, payload, want_headers=False, stream=False, timeout=180, no_cache=False,
         task_type=None):
    body = json.dumps(payload).encode()
    headers_out = {
        "Authorization": f"Bearer {KEY}",
        "Content-Type": "application/json",
    }
    if task_type:
        # The bandit sampling-key hint (slice 2's seam; unknown values 400 loudly
        # gateway-side, so a typo here fails the run instead of polluting a posterior).
        headers_out["X-Task-Type"] = task_type
    if no_cache:
        # The corpus measures MODELS, not the cache, and it must be off for two
        # independent reasons.
        #
        # Bake-off: a cached answer measures nothing about the model under test.
        # Worse, these suites are semantically clustered - GSM8K word problems
        # resemble each other closely in embedding space - so the semantic tier
        # can serve one problem's answer for a different problem. That reads as
        # the model being wrong when the cache misfired.
        #
        # Bandit: a cache hit is a routing decision that never happened, so it
        # starves the posteriors. That interaction is already filed.
        headers_out["X-Cache-Control"] = "no-cache"
    req = urlreq.Request(URL + path, data=body, method="POST", headers=headers_out)
    # THE TTFT CLOCK STARTS HERE, before the request is sent, not after urlopen
    # returns. urlopen blocks until the response HEADERS arrive, and an enforcing
    # OUTPUT guardrail (response-blocked-pattern and response-pii both ship
    # enabled and enforcing) buffers the whole stream before replaying it - so
    # with the clock started after urlopen, essentially all of the waiting falls
    # outside the measurement and TTFT reads 0-17ms against multi-second totals.
    # That was not the guardrail distorting the number; it was the number
    # excluding the wait by construction, and it would understate even with
    # buffering off by omitting connect, send and the upstream's first byte.
    sent_at = time.monotonic()
    try:
        resp = urlreq.urlopen(req, timeout=timeout)
    except urlerror.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode("utf-8", "replace"), None
    except Exception as e:
        return 0, {}, str(e), None

    headers = dict(resp.headers)
    if not stream:
        return resp.status, headers, resp.read().decode("utf-8", "replace"), None

    # SSE: reassemble deltas into a normal completion object. The README calls
    # this its own test - for a temperature-0 prompt the concatenated deltas
    # should equal the non-streamed answer, and a divergence is a translation
    # bug rather than a model difference.
    #
    # THE ERROR EVENT IS PART OF THE CONTRACT. A mid-stream failure arrives
    # after the 200 has already committed, so the gateway (per OpenAI's
    # streaming contract) sends one in-band  data: {"error": {...}}  event and
    # completes WITHOUT [DONE]. The first version of this loop flattened such a
    # stream into an empty completion - no id, no usage, finish_reason None -
    # which the scorer then mislabelled as a malformed response. The gateway
    # behaved correctly; the checker manufactured the violation. An error event
    # now ends assembly and is returned as an error, with where it arrived: an
    # error after partial content still voids the response (grading a
    # truncation as the model's answer would poison accuracy the same way).
    ttft = None
    stream_error = None
    content_chars = 0
    started = sent_at
    assembled = {"choices": [{"index": 0, "message": {"role": "assistant", "content": ""},
                              "finish_reason": None}]}
    for raw in resp:
        line = raw.decode("utf-8", "replace").strip()
        if not line.startswith("data:"):
            continue
        data = line[5:].strip()
        if data == "[DONE]":
            break
        try:
            chunk = json.loads(data)
        except json.JSONDecodeError:
            continue
        if isinstance(chunk, dict) and isinstance(chunk.get("error"), dict):
            stream_error = chunk["error"]
            break                     # the contract: nothing meaningful follows
        if ttft is None:
            ttft = int((time.monotonic() - started) * 1000)
        for field in ("id", "object", "created", "model", "usage"):
            if chunk.get(field) is not None:
                assembled[field] = chunk[field]
        for ch in chunk.get("choices") or []:
            delta = ch.get("delta") or {}
            if delta.get("content"):
                assembled["choices"][0]["message"]["content"] += delta["content"]
                content_chars += len(delta["content"])
            if ch.get("finish_reason"):
                assembled["choices"][0]["finish_reason"] = ch["finish_reason"]
    if stream_error is not None:
        return resp.status, headers, {
            "_stream_error": stream_error,
            "_after_content_chars": content_chars,
        }, ttft
    assembled["object"] = "chat.completion"
    return resp.status, headers, assembled, ttft


def grade(rec, response):
    """Inline grading, so feedback can carry the verdict. Same graders as the report."""
    check = rec["check"]
    if check["type"] == "python_asserts":
        # Executes model-generated code. Skipped inline by default; the offline
        # scorer runs it in whatever sandbox you point it at.
        return None
    try:
        return bool(GRADERS[check["type"]](text_of(response), check))
    except Exception:
        return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["bakeoff", "bandit"], required=True)
    ap.add_argument("--model", required=True,
                    help="bakeoff: a model id. bandit: the routing group name.")
    ap.add_argument("--corpus", default="chat_corpus_3000.jsonl")
    ap.add_argument("--out", required=True)
    ap.add_argument("--sample", type=int, default=0,
                    help="take N per suite instead of all (seeded, so reruns match)")
    ap.add_argument("--suites", default="",
                    help="comma-separated subset, e.g. gsm8k,mmlu")
    ap.add_argument("--rps", type=float, default=2.0,
                    help="pace. Chinese providers often cap low; slower is safer.")
    ap.add_argument("--grade-code", action="store_true",
                    help="run MBPP asserts inline too. Executes model code - container only.")
    ap.add_argument("--no-feedback", action="store_true",
                    help="bandit mode without posting grades. Measures nothing; for wiring checks.")
    args = ap.parse_args()

    if not KEY:
        sys.exit("set POINTSMAN_KEY to your virtual key")

    records = [json.loads(l) for l in open(args.corpus)]
    if args.suites:
        want = set(args.suites.split(","))
        records = [r for r in records if r["suite"] in want]
    if args.sample:
        by_suite = defaultdict(list)
        for r in records:
            by_suite[r["suite"]].append(r)
        rng = random.Random(20260823)          # same seed as the corpus build
        records = []
        for suite in sorted(by_suite):
            pool = by_suite[suite]
            records.extend(rng.sample(pool, min(args.sample, len(pool))))
        records.sort(key=lambda r: r["id"])

    # Resume: 3000 requests will not survive a laptop lid closing. Skip what
    # is already written rather than paying for it twice.
    done = set()
    if os.path.exists(args.out):
        for line in open(args.out):
            try:
                done.add(json.loads(line)["id"])
            except Exception:
                pass
        if done:
            print(f"resuming: {len(done)} already in {args.out}")

    todo = [r for r in records if r["id"] not in done]
    print(f"{len(todo)} requests, mode={args.mode}, model={args.model}, "
          f"pacing {args.rps}/s -> {args.out}")

    interval = 1.0 / args.rps if args.rps > 0 else 0
    counts = defaultdict(int)
    no_decision_id = 0
    started_all = time.monotonic()

    with open(args.out, "a") as out:
        for i, rec in enumerate(todo, 1):
            body = dict(rec["body"])
            body["model"] = args.model
            streaming = bool(body.get("stream"))
            task_type = TASK_TYPES[rec["suite"]]     # KeyError on purpose: see the dict

            t0 = time.monotonic()
            status, headers, payload, ttft = post(
                "/v1/chat/completions", body, stream=streaming, no_cache=True,
                task_type=task_type)
            latency = int((time.monotonic() - t0) * 1000)

            # Never null: a missing header would become a None key in the
            # report's stats dict and break its sort. "unknown" is also a
            # visible signal that something did not name its provider.
            provider = (headers.get("X-Served-Provider")
                        or headers.get("x-served-provider") or "unknown")
            decision = headers.get("X-Decision-Id") or headers.get("x-decision-id")
            cache = headers.get("X-Cache") or headers.get("x-cache")

            stream_error = None
            if status == 200 and streaming:
                if isinstance(payload, dict) and "_stream_error" in payload:
                    # A correctly delivered in-band error event: the 200 was
                    # already committed, so the HTTP status is honest - the
                    # ERROR field carries the truth. Recorded as a failure,
                    # never assembled into a completion (the pre-fix shape the
                    # scorer mislabelled as malformed).
                    se = payload["_stream_error"]
                    after = payload.get("_after_content_chars", 0)
                    where = (f"after {after} content chars" if after
                             else "before any content")
                    stream_error = se
                    response = None
                    error = (f"mid-stream error event ({where}): "
                             f"{se.get('message')} "
                             f"[type={se.get('type')}, code={se.get('code')}]")
                else:
                    response, error = payload, None
            elif status == 200:
                try:
                    response, error = json.loads(payload), None
                except json.JSONDecodeError:
                    response, error = None, "response was not JSON"
            else:
                response, error = None, payload[:400]

            counts[provider] += 1
            if cache and cache != "MISS":
                counts["_cached"] += 1
            if status != 200 or error is not None:
                counts["_failed"] += 1

            out.write(json.dumps({
                "id": rec["id"], "provider": provider, "status": status,
                "latency_ms": latency, "ttft_ms": ttft,
                "cache": cache, "decision_id": decision, "task_type": task_type,
                "response": response, "error": error,
                "stream_error": stream_error,
            }) + "\n")
            out.flush()

            # The loop the learner needs. Grade, then tell the gateway.
            if args.mode == "bandit" and not args.no_feedback and response is not None:
                if decision is None:
                    no_decision_id += 1
                else:
                    if rec["check"]["type"] == "python_asserts" and not args.grade_code:
                        verdict = None
                    else:
                        verdict = grade(rec, response)
                    if verdict is not None:
                        fstatus, _, _, _ = post("/v1/feedback",
                                                {"decision_id": decision, "rating": 1 if verdict else -1},
                                                timeout=15)
                        counts["_rated"] += 1   # ATTEMPTED, whatever happened next
                        counts[feedback_outcome(fstatus)] += 1

            if i % 50 == 0 or i == len(todo):
                elapsed = time.monotonic() - started_all
                rate = i / elapsed if elapsed else 0
                served = {k: v for k, v in counts.items() if not k.startswith("_")}
                print(f"  {i}/{len(todo)}  {rate:.1f}/s  failed={counts['_failed']}  "
                      f"feedback attempted={counts['_rated']} acknowledged={counts['_fb_acknowledged']} "
                      f"rate_limited={counts['_fb_rate_limited']} refused={counts['_fb_refused']} "
                      f"transport_error={counts['_fb_transport_error']}  cached={counts['_cached']}  served={served}")

            if interval:
                time.sleep(max(0, interval - (time.monotonic() - t0)))

    if args.mode == "bandit" and no_decision_id:
        print(f"\nWARNING: {no_decision_id} responses carried no X-Decision-Id, so no")
        print("feedback was posted for them. If that is most of the run, the group is")
        print("not bandit-routed and this run measures nothing about learning.")

    if args.mode == "bandit" and not args.no_feedback:
        print(f"\nfeedback: attempted={counts['_rated']} acknowledged(202)={counts['_fb_acknowledged']} "
              f"rate_limited(429)={counts['_fb_rate_limited']} refused={counts['_fb_refused']} "
              f"transport_error={counts['_fb_transport_error']}")
        print("APPLIED IS UNKNOWN from here: the gateway answers 202 whether or not the rating was correlated, "
              "enqueued or applied. Count applied ratings from the learner (GET /policy/receipts), never from 202s.")
    print(f"\ndone. score with:\n  python3 score.py {args.corpus} {args.out}")


if __name__ == "__main__":
    main()
