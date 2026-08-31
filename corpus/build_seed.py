#!/usr/bin/env python3
"""Build a /policy/seed document from the bake-off results.

    python3 build_seed.py --tenant <uuid> [--composition rate] [--key-map run-py] > seed.json
    curl -sS -XPOST localhost:8081/policy/seed -H 'content-type: application/json' -d @seed.json

WHY THIS IS A SEPARATE SCRIPT AND NOT SOMETHING THE SERVICE DOES AT BOOT. An operator decides to
seed, with what data, at what strength. A gateway that silently pre-loads beliefs from a file on
startup is a gateway whose routing cannot be explained: the operator did not choose it, cannot see
when it happened, and cannot tell it from learning. So this produces a DOCUMENT you can read
before you POST it, and the service records what it accepted, what it refused and where you said
the numbers came from.

THE PRIOR MEAN IS A REWARD, NOT AN ACCURACY. The bandit's posterior is a belief about the REWARD,
and the reward is not the same number as the accuracy - it composes latency, relative cost and
length sanity too, in a shape that depends on which composition is running. So this script
replays each arm's recorded bake-off requests through the SAME arithmetic the gateway uses
(compose_ab.py's, which is checked against the JVM's own pins by `compose_ab.py --selftest`) and
takes the mean composed reward per (key, arm). Pass --composition to match the gateway you are
seeding; a prior computed under one composition is not a prior for another, which is why the key
the document names carries the composition tag.

MBPP is excluded by default (--no-exec) exactly as the bake-off table excludes it: grading it
means executing 2000 subprocesses. Pass --exec to include it.
"""
from __future__ import annotations

import argparse
import json
import sys

import compose_ab as cab

#: The gateway's closed X-Task-Type vocabulary (TaskTypeClassifier.HINT_VOCABULARY). Mirrored here
#: only to refuse a document the gateway could never match; growing the set is a code change there.
HINT_VOCABULARY = {"code", "summarize", "extract", "chat", "reasoning", "knowledge"}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tenant", required=True,
                    help="the tenant id the sampling keys are built for (the org UUID for "
                         "org-scoped traffic - it must match what the gateway sends)")
    ap.add_argument("--composition", choices=("additive", "rate"), default="additive",
                    help="the reward composition the gateway you are seeding is running")
    ap.add_argument("--key-map", choices=("run-py", "merged-chat", "single"), default="run-py",
                    help="how suites map onto TASK TYPES; see compose_ab.py. Defaults to run.py's "
                         "current mapping, which is what a run will actually send")
    ap.add_argument("--strength", type=float, default=10.0,
                    help="equivalent-observation count (the learner's default is 10; the ruling "
                         "is at ThompsonRegistry.seed)")
    ap.add_argument("--exec", dest="run_code", action="store_true",
                    help="grade MBPP by executing its asserts (slow)")
    args = ap.parse_args()

    # compose_ab.py's "suite" map is deliberately NOT offered here. It names keys after suites
    # (mmlu, gsm8k), and those are not legal X-Task-Type values - the vocabulary is closed and the
    # header would 400 - so a document built that way seeds keys the gateway can never produce.
    # Nothing would report the mistake: the real keys simply stay at Beta(1,1) and the warm start
    # silently buys nothing. The check below is the same rule applied to whatever map is chosen.
    illegal = sorted({cab.key_of(suite, args.key_map) for suite in
                      ("gsm8k", "mbpp", "mmlu", "hellaswag")} - HINT_VOCABULARY)
    if illegal:
        print(f"refusing: key-map {args.key_map!r} produces task types the gateway's closed hint "
              f"vocabulary does not accept: {illegal}. Those keys could never be created by a "
              f"real request, so seeding them would buy nothing and say nothing.", file=sys.stderr)
        return 2

    _, obs = cab.load(run_code=args.run_code)
    ids = [rid for rid in sorted(obs) if len(obs[rid]) >= 2]

    # {key: {arm: [rewards]}} - the composed reward each arm ACTUALLY earned on each request it
    # answered. Full information: every arm answered every request, so no arm's prior is built
    # from a biased subsample of the corpus, which is the whole reason offline data is usable here.
    totals: dict[str, dict[str, list[float]]] = {}
    for rid in ids:
        arms = sorted(obs[rid])
        key = f"{args.tenant}:{cab.key_of(obs[rid][arms[0]]['suite'], args.key_map)}"
        if args.composition != "additive":
            key += f"|rc={args.composition}"
        for arm in arms:
            o = obs[rid][arm]
            prompt, completion = o["prompt_tokens"], o["completion_tokens"]
            o = dict(o, cost=cab.cost_of(o, prompt, completion))
            if o["correct"] is None:
                # The correctness of this request was never measured (MBPP without --exec). A
                # prior composed from it would be a pure EFFICIENCY prior wearing a quality
                # prior's clothes - the arm would start favoured for being fast and cheap on
                # requests nobody checked. Skip it: the key simply gets no prior, which is the
                # honest outcome and leaves it at Beta(1,1) where it belongs.
                continue
            if o["failed"]:
                reward = 0.0                       # the hard-failure floor, both compositions
            else:
                candidate_costs = [cab.cost_of(obs[rid][a], prompt, completion) for a in arms]
                c = cab.components(o, candidate_costs, o["correct"])
                reward = cab.COMPOSE[args.composition](c, o)
                if reward is None:
                    continue                       # no quality signal: no observation to average
            totals.setdefault(key, {}).setdefault(arm, []).append(reward)

    keys = {k: {arm: round(sum(v) / len(v), 6) for arm, v in arms.items() if v}
            for k, arms in totals.items()}
    counts = {k: {arm: len(v) for arm, v in arms.items()} for k, arms in totals.items()}

    doc = {
        "keys": keys,
        "strength": args.strength,
        # The provenance line that will one day be the only record of why an arm started where it
        # did. It says what was measured, how many requests it rests on, and under which reward.
        "source": (f"bakeoff corpus, composition={args.composition}, key-map={args.key_map}, "
                   f"mbpp={'graded' if args.run_code else 'excluded'}, "
                   f"n per key/arm={json.dumps(counts, sort_keys=True)}"),
    }
    json.dump(doc, sys.stdout, indent=2, sort_keys=True)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
