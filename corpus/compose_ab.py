#!/usr/bin/env python3
"""Replay the bake-off through BOTH reward compositions and put the two runs side by side.

    python3 corpus/compose_ab.py [--exploration 0.05] [--seed 7] [--no-exec]

WHAT THIS IS. Every one of the five bake-off models answered every one of the same 600 requests,
so the results on disk are FULL-INFORMATION offline data: for any request and any arm, the answer
the arm would have given is known, along with its real latency and its real token counts. That is
exactly the setting an offline replay is valid in - the counterfactual is not estimated, it is
recorded - and it is the same property OrcaRouter's offline initialisation relies on.

So the bandit is replayed for real: one Thompson posterior per (suite) key, an arm sampled per
request from the current posterior, the SAMPLED arm's recorded answer graded, a reward composed
from its recorded latency, tokens and correctness, and the posterior updated. The only thing that
changes between the two runs is the reward composition. Everything else - the corpus order, the
seed, the exploration floor, the sampler, the weights, the prices - is held identical.

WHAT THIS IS NOT. It is not the live A/B. It replays the bake-off's own 600 requests per model
rather than the 3000-request bandit corpus, it cannot observe anything the recorded runs did not
(no cache, no failures beyond the ones recorded, no fallback ladder), and its verdict is about
these four suites on these five models. It is the cheap, reproducible, free half of the comparison;
the live run is still owed.

The arithmetic mirrors the gateway exactly. Any divergence is a bug in this file, not a finding:
  latency   clamp01(1 - (lat - target)/target),  target 2000ms
  length    0 tokens -> 0.0 ; finish_reason=length -> 0.3 ; completion > 40*prompt -> 0.5 ; else 1.0
  cost      clamp01(1 - (c - min)/(max - min)) over the candidate set's HYPOTHETICAL costs at
            this request's token counts; absent with <2 candidates or a degenerate range
  weights   latency 1.0, length 0.5, explicit 3.0, cost-weight 1.0
  additive  SUM(w*c)/SUM(w) over present components
  rate      quality / (1 + latency/2000 + cost_weight*(1 - cost_score)),
            quality = SUM(w*c)/SUM(w) over the NON-consumption components present
  events    a request-time reward (weight 1, no explicit signal) then a feedback event carrying
            the correctness with the explicit weight - the same two-event flow the live path has
  update    Agrawal-Goyal binarization, w Bernoulli draws, Beta(1,1) prior, gamma=1, no cap
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from collections import defaultdict

import score as scorer   # the bake-off's own graders - one grading rule, not a second opinion

HERE = os.path.dirname(os.path.abspath(__file__))

# ── the arms: file, arm id, and the price the gateway would have charged ──────
# USD per 1M tokens (in / out), as configured for the bandit run.
ARMS = [
    ("gpt.jsonl",        "openai:gpt-4o-mini",          0.15,  0.60),
    ("ds.jsonl",         "deepseek:deepseek-chat",      0.27,  1.10),
    ("claude.jsonl",     "anthropic:claude-sonnet-4-5", 3.00, 15.00),
    ("grok.jsonl",       "grok:grok-4.3",               3.00, 15.00),
    # kimi.jsonl is NOT used: 559 of its 600 rows were served by gpt-4o-mini through a fallback,
    # so it records another arm's answers under Kimi's name. kimi-rerun.jsonl is the clean run.
    ("kimi-rerun.jsonl", "kimi:kimi-k2.6",              0.60,  2.50),
]

LATENCY_TARGET_MS = 2000.0
W_LATENCY, W_LENGTH, W_EXPLICIT, COST_WEIGHT = 1.0, 0.5, 3.0, 1.0
CONSUMPTION = {"latency", "cost"}


def clamp01(v: float) -> float:
    return min(1.0, max(0.0, v))


def length_sanity(prompt: int | None, completion: int, finish_reason: str | None) -> float:
    if completion == 0:
        return 0.0
    if finish_reason == "length":
        return 0.3
    p = max(1, prompt or 1)
    if completion > 40 * p:
        return 0.5
    return 1.0


def components(obs: dict, candidate_costs: list[float], explicit: float | None) -> dict[str, float]:
    """The per-component breakdown, identical under both compositions (that is the point)."""
    c: dict[str, float] = {}
    c["latency"] = clamp01(1.0 - (obs["latency_ms"] - LATENCY_TARGET_MS) / LATENCY_TARGET_MS)
    c["length"] = length_sanity(obs["prompt_tokens"], obs["completion_tokens"], obs["finish_reason"])
    if len(candidate_costs) >= 2:
        lo, hi = min(candidate_costs), max(candidate_costs)
        if hi - lo > 1e-12:
            c["cost"] = clamp01(1.0 - (obs["cost"] - lo) / (hi - lo))
    if explicit is not None:
        c["explicit"] = clamp01(explicit)
    return c


def weight_of(name: str) -> float:
    return {"latency": W_LATENCY, "length": W_LENGTH,
            "explicit": W_EXPLICIT, "cost": COST_WEIGHT}[name]


def compose_additive(c: dict[str, float]) -> float | None:
    num = sum(weight_of(k) * v for k, v in c.items())
    den = sum(weight_of(k) for k in c)
    return clamp01(num / den) if den > 0 else 0.5


def compose_rate(c: dict[str, float], obs: dict) -> float | None:
    quality_num = sum(weight_of(k) * v for k, v in c.items() if k not in CONSUMPTION)
    quality_den = sum(weight_of(k) for k in c if k not in CONSUMPTION)
    if quality_den <= 0:
        return None                       # no numerator: the reward is ABSENT, never zero
    cycle = 1.0 + obs["latency_ms"] / LATENCY_TARGET_MS
    if "cost" in c:
        cycle += COST_WEIGHT * (1.0 - c["cost"])
    return clamp01((quality_num / quality_den) / cycle)


COMPOSE = {
    "additive": lambda c, obs: compose_additive(c),
    "rate": compose_rate,
}


# ── loading: one observation per (request id, arm) ────────────────────────────

def load(run_code: bool) -> tuple[dict, dict]:
    corpus = {json.loads(l)["id"]: json.loads(l)
              for l in open(os.path.join(HERE, "chat_corpus_3000.jsonl"))}
    obs: dict[str, dict[str, dict]] = defaultdict(dict)   # id -> arm -> observation
    for filename, arm, price_in, price_out in ARMS:
        path = os.path.join(HERE, filename)
        for line in open(path):
            res = json.loads(line)
            rec = corpus.get(res["id"])
            if rec is None:
                continue
            resp = res.get("response") or {}
            failed = (res.get("status") != 200 or res.get("error") or res.get("stream_error")
                      or not resp or scorer.is_empty_stream_shell(resp))
            usage = resp.get("usage") or {}
            check = rec["check"]
            if check["type"] == "python_asserts" and not run_code:
                correct = None            # MBPP excluded from accuracy, as the bake-off table is
            elif failed:
                correct = 0.0
            else:
                try:
                    correct = 1.0 if scorer.GRADERS[check["type"]](scorer.text_of(resp), check) else 0.0
                except Exception:
                    correct = 0.0
            prompt = usage.get("prompt_tokens") or 0
            completion = usage.get("completion_tokens") or 0
            obs[res["id"]][arm] = {
                "failed": bool(failed),
                "latency_ms": float(res.get("latency_ms") or 0),
                "prompt_tokens": prompt,
                "completion_tokens": completion,
                "finish_reason": ((resp.get("choices") or [{}])[0]).get("finish_reason"),
                "correct": correct,
                "price_in": price_in,
                "price_out": price_out,
                "suite": rec["suite"],
            }
    return corpus, obs


def cost_of(o: dict, prompt: int, completion: int) -> float:
    """The gateway's two-band price at THIS request's token counts (RewardReporter's own rule)."""
    return prompt / 1e6 * o["price_in"] + completion / 1e6 * o["price_out"]


# ── the replay ────────────────────────────────────────────────────────────────

class Beta:
    __slots__ = ("a", "b")

    def __init__(self) -> None:
        self.a = 1.0
        self.b = 1.0

    @property
    def mean(self) -> float:
        return self.a / (self.a + self.b)


#: run.py's CURRENT suite -> X-Task-Type mapping. Mirror it when that dict changes, or --key-map
#: run-py silently stops replaying what a fresh run would actually send. Since the `knowledge`
#: value landed this is a 1:1 suite-to-key partition, so it agrees with --key-map suite on which
#: requests share a posterior and differs only in what the keys are CALLED.
RUN_PY_KEYS = {"gsm8k": "reasoning", "mbpp": "code", "mmlu": "knowledge", "hellaswag": "chat"}

#: The PRE-SPLIT mapping, kept because the finding rests on it: mmlu and hellaswag shared "chat",
#: and that merge is what produced the 3000-request run's reported ranking inversion. Keeping it
#: named means the finding stays reproducible AFTER the fix, rather than becoming a claim about a
#: version of the code nobody can run any more.
MERGED_CHAT_KEYS = {"gsm8k": "reasoning", "mbpp": "code", "mmlu": "chat", "hellaswag": "chat"}


def key_of(suite: str, key_map: str) -> str:
    if key_map == "suite":
        return suite
    if key_map == "single":
        return "chat"
    if key_map == "merged-chat":
        return MERGED_CHAT_KEYS.get(suite, "chat")
    return RUN_PY_KEYS.get(suite, "chat")


def replay(composition: str, obs: dict, ids: list[str], rng, exploration: float,
           key_map: str = "suite", feedback: bool = True) -> dict:
    """One bandit run under one composition.

    Posteriors are keyed per suite - the sampling key's task half - because the whole point of the
    task-hint work is that arms rank differently per task, and a blended key would hide exactly the
    distinction the corpus contains. ``key_map`` selects the mapping: "suite" is one posterior per
    suite, "run-py" is run.py's current mapping, "merged-chat" is the PRE-SPLIT mapping in which
    mmlu and hellaswag shared "chat" (the one that produced the reported ranking inversion), and
    "single" folds everything into one, which is what happens with no hint at all.

    ``feedback`` off drops the explicit event entirely: a deployment with no ratings and no judge,
    which is the default configuration."""
    post: dict[str, dict[str, Beta]] = defaultdict(lambda: defaultdict(Beta))
    served = []
    absent_rewards = 0

    for rid in ids:
        arms = sorted(obs[rid])
        if len(arms) < 2:
            continue
        suite = obs[rid][arms[0]]["suite"]
        key = post[key_of(suite, key_map)]

        if rng.random() < exploration:
            arm = arms[rng.integers(len(arms))]
        else:
            draws = {a: rng.beta(key[a].a, key[a].b) for a in arms}
            arm = max(draws, key=lambda a: draws[a])

        o = obs[rid][arm]
        prompt, completion = o["prompt_tokens"], o["completion_tokens"]
        o = dict(o, cost=cost_of(o, prompt, completion))
        candidate_costs = [cost_of(obs[rid][a], prompt, completion) for a in arms]

        if o["failed"]:
            # The hard-failure floor, identical under both shapes: 0.0, an override.
            update(key[arm], 0.0, 1.0, rng)
            served.append((suite, arm, o, 0.0))
            continue

        # Event 1: the request-time reward. No explicit signal is available at request time.
        c = components(o, candidate_costs, None)
        r = COMPOSE[composition](c, o)
        if r is None:
            absent_rewards += 1
        else:
            update(key[arm], r, 1.0, rng)

        # Event 2: the feedback reward, carrying the explicit weight (the live two-event flow).
        if feedback and o["correct"] is not None:
            update(key[arm], o["correct"], W_EXPLICIT, rng)

        served.append((suite, arm, o, r))

    return {"posteriors": post, "served": served, "absent_rewards": absent_rewards}


def update(beta: Beta, reward: float, weight: float, rng) -> None:
    """Agrawal-Goyal binarization with a pseudocount, mirroring ThompsonSampler.update."""
    whole = int(weight)
    frac = weight - whole
    b = sum(1.0 if rng.random() < reward else 0.0 for _ in range(whole))
    if frac > 0:
        b += frac * (1.0 if rng.random() < reward else 0.0)
    beta.a += b
    beta.b += weight - b


# ── reporting ─────────────────────────────────────────────────────────────────

def report(name: str, run: dict) -> None:
    served = run["served"]
    n = len(served)
    graded = [s for s in served if s[2]["correct"] is not None]
    acc = sum(s[2]["correct"] for s in graded) / len(graded) if graded else 0.0
    lat = sum(s[2]["latency_ms"] for s in served) / n if n else 0.0
    spend = sum(s[2]["cost"] for s in served)

    print(f"\n=== {name} ===")
    print(f"requests {n}   accuracy {acc:6.1%}   mean latency {lat:7.0f}ms   "
          f"spend ${spend:.4f}   absent rewards {run['absent_rewards']}")

    share: dict[str, int] = defaultdict(int)
    for _, arm, _, _ in served:
        share[arm] += 1
    print("  traffic share:", "  ".join(
        f"{a.split(':')[1]}={share[a] / n:.1%}" for a in sorted(share, key=lambda a: -share[a])))

    for suite in sorted(run["posteriors"]):
        arms = run["posteriors"][suite]
        ranked = sorted(arms.items(), key=lambda kv: -kv[1].mean)
        print(f"  {suite:10s} " + "  ".join(
            f"{a.split(':')[1]}={b.mean:.3f}(n={int(b.a + b.b - 2)})" for a, b in ranked))


def truth_table(obs: dict, ids: list[str]) -> None:
    """Ground truth from the same data, so the two runs can be read against something."""
    by_arm: dict[str, dict[str, list]] = defaultdict(lambda: defaultdict(list))
    for rid in ids:
        for arm, o in obs[rid].items():
            if o["correct"] is not None:
                by_arm[arm]["correct"].append(o["correct"])
            by_arm[arm]["latency"].append(o["latency_ms"])
            by_arm[arm]["cost"].append(cost_of(o, o["prompt_tokens"], o["completion_tokens"]))
    print("\n=== ground truth (every arm on every request, MBPP excluded from accuracy) ===")
    for arm in sorted(by_arm, key=lambda a: -(sum(by_arm[a]["correct"]) / max(1, len(by_arm[a]["correct"])))):
        d = by_arm[arm]
        acc = sum(d["correct"]) / len(d["correct"]) if d["correct"] else 0.0
        print(f"  {arm:32s} accuracy {acc:6.1%}   mean latency {sum(d['latency']) / len(d['latency']):7.0f}ms"
              f"   mean cost ${sum(d['cost']) / len(d['cost']):.6f}")


def selftest() -> int:
    """The three values RewardCompositionTest pins on the JVM side, recomputed here.

    This file claims to mirror the gateway's arithmetic exactly, and a claim like that rots the
    first time either side changes. These are the same signals as the JVM's M_WTP_DIAL,
    M_QUALITY_NOT_OUTVOTED and M_RATE_NO_QUALITY_ABSENT, with the numbers those tests assert.
    """
    dearest = {"latency_ms": 2000, "prompt_tokens": 400, "completion_tokens": 200,
               "finish_reason": "stop", "cost": 0.030}
    c = components(dearest, [0.001, 0.030], 1.0)
    assert abs(compose_rate(c, dearest) - 1.0 / 3.0) < 1e-9, "M_WTP_DIAL: priciest arm costs one extra cycle"

    wrong = {"latency_ms": 1173, "prompt_tokens": 400, "completion_tokens": 200,
             "finish_reason": "stop", "cost": 0.001}
    cw = components(wrong, [0.001, 0.030], 0.0)
    assert compose_additive(cw) > 0.3, "M_QUALITY_NOT_OUTVOTED: the shipped shape scores it respectably"
    assert compose_rate(cw, wrong) < 0.1, "M_QUALITY_NOT_OUTVOTED: the rate shape scores it near zero"

    nothing = {"latency_ms": 1000, "prompt_tokens": None, "completion_tokens": 0,
               "finish_reason": None, "cost": 0.0}
    assert compose_rate({"latency": 1.0}, nothing) is None, "M_RATE_NO_QUALITY_ABSENT: no numerator, no rate"

    print("selftest ok: the arithmetic here matches RewardCompositionTest's pins")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--exploration", type=float, default=0.05,
                    help="R4 exploration floor (gateway default 0.05)")
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--seeds", type=int, default=1,
                    help="run this many consecutive seeds and report the mean and range. One "
                         "seed is one draw, and a bandit run is a random process - a single-seed "
                         "difference is not a result.")
    ap.add_argument("--suite", default=None,
                    help="replay only one suite (gsm8k, mmlu, hellaswag, mbpp) - the quality "
                         "spread between these arms is not the same on all four")
    ap.add_argument("--key-map", choices=("suite", "run-py", "merged-chat", "single"),
                    default="suite",
                    help="suite: one posterior per suite. run-py: run.py's current mapping. "
                         "merged-chat: the PRE-SPLIT mapping in which mmlu and hellaswag shared "
                         "'chat' - this is the one that reproduces the reported inversion. "
                         "single: no hint at all, everything in one posterior.")
    ap.add_argument("--no-feedback", action="store_true",
                    help="drop the explicit event: a deployment with no ratings and no judge, "
                         "which is the DEFAULT configuration")
    ap.add_argument("--no-exec", action="store_true",
                    help="skip MBPP code execution (its rows then carry no quality signal)")
    ap.add_argument("--selftest", action="store_true",
                    help="check this file's arithmetic against RewardCompositionTest's JVM pins")
    args = ap.parse_args()

    if args.selftest:
        return selftest()

    try:
        import numpy as np
    except ImportError:
        print("numpy is required: pip install numpy", file=sys.stderr)
        return 2

    corpus, obs = load(run_code=not args.no_exec)
    ids = [rid for rid in sorted(obs) if len(obs[rid]) >= 2]
    if args.suite:
        ids = [rid for rid in ids if next(iter(obs[rid].values()))["suite"] == args.suite]
    print(f"replaying {len(ids)} requests over {len(ARMS)} arms, "
          f"exploration floor {args.exploration}, seed {args.seed}")
    truth_table(obs, ids)

    seeds = [args.seed + i for i in range(max(1, args.seeds))]
    summary: dict[str, list[tuple[float, float, float]]] = {}
    for composition in ("additive", "rate"):
        rows = []
        for seed in seeds:
            # Same seed for both compositions: the ONLY difference between the two runs is the
            # composition. Everything else - order, draws, floor, weights, prices - is held.
            run = replay(composition, obs, ids, np.random.default_rng(seed), args.exploration,
                         key_map=args.key_map, feedback=not args.no_feedback)
            if len(seeds) == 1:
                report(composition, run)
            served = run["served"]
            graded = [s for s in served if s[2]["correct"] is not None]
            rows.append((
                sum(s[2]["correct"] for s in graded) / len(graded) if graded else 0.0,
                sum(s[2]["latency_ms"] for s in served) / len(served),
                sum(s[2]["cost"] for s in served),
            ))
        summary[composition] = rows

    if len(seeds) > 1:
        print(f"\n=== the two runs, over {len(seeds)} seeds ===")
        print(f"{'composition':12s} {'accuracy':>22s} {'mean latency':>20s} {'spend':>18s}")
        for composition, rows in summary.items():
            acc = [r[0] for r in rows]
            lat = [r[1] for r in rows]
            spend = [r[2] for r in rows]
            print(f"{composition:12s} "
                  f"{sum(acc) / len(acc):8.1%} [{min(acc):.1%}-{max(acc):.1%}] "
                  f"{sum(lat) / len(lat):11.0f}ms [{min(lat):.0f}-{max(lat):.0f}] "
                  f"{sum(spend) / len(spend):11.4f} [{min(spend):.4f}-{max(spend):.4f}]")
        wins = sum(1 for a, r in zip(summary["additive"], summary["rate"]) if r[0] > a[0])
        print(f"\nrate is more accurate on {wins} of {len(seeds)} seeds. It pays for that in "
              f"latency and money, which is the trade the composition is FOR - not a side effect.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
