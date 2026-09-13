# Pointsman gateway test corpus

The original quality corpus and arrival trace were assembled on 2026-08-23.
For current live-provider contract testing, use [LIVE-VALIDATION.md](LIVE-VALIDATION.md):
it preserves the original 3,000 inputs and adds multilingual conversations, tool
exchanges and long-context scenarios with a stricter runner.

## `chat_corpus_3000.jsonl`

3000 chat-completions requests, one JSON object per line, every one carrying
machine-checkable ground truth. No LLM judge is needed anywhere in the loop.

```json
{
  "id": "gsm8k-0417",
  "suite": "gsm8k",
  "check": {"type": "numeric_exact", "expected": "18"},
  "stream": true,
  "body": {
    "model": "{{MODEL}}",
    "messages": [{"role": "user", "content": "..."}],
    "max_tokens": 640,
    "temperature": 0,
    "stream": true
  }
}
```

Substitute your own model id for `{{MODEL}}` and POST `body` unchanged to
`/v1/chat/completions`. Everything outside `body` is harness metadata.

| suite | n | check | what it exercises |
|---|---|---|---|
| gsm8k | 1000 | `numeric_exact` | multi-step reasoning, long-ish outputs (640 max tokens) |
| mmlu | 1000 | `letter_exact` | 57 subjects, breadth, very short outputs (16 max tokens) |
| hellaswag | 600 | `letter_exact` | commonsense, short outputs |
| mbpp | 400 | `python_asserts` | code generation, scored by running the reference asserts |

`temperature` is 0 throughout so a rerun is comparable to the last one.
`stream` is true on exactly half of every suite, so the streaming path gets
equal coverage instead of being an afterthought. MMLU and HellaSwag are
capped at 16 output tokens, which makes 1600 of the 3000 requests cost almost
nothing on the completion side.

**Sources.** GSM8K from `openai/grade-school-math` (MIT). MMLU test split via
the `FranxYao/chain-of-thought-hub` mirror of Hendrycks et al. (MIT).
HellaSwag validation split from `rowanz/hellaswag` (MIT). MBPP from
`google-research/google-research` (CC-BY-4.0 / Apache-2.0). Sampling seed is
20260823; `build.py` reproduces the exact file.

Three of these four suites (MMLU, HellaSwag, GSM8K, MBPP) are also RouterBench
task sources, so if you later replay RouterBench offline against the bandit,
the task mix lines up and the two results are talking about the same thing.

## `arrivals_burstgpt_3000.csv`

3000 arrival offsets lifted from a contiguous busy window of BurstGPT, the
Azure OpenAI production trace. 294 seconds, 10.2 requests/second mean, and
genuinely bursty rather than uniform. Columns: `seq`, `offset_seconds`,
`src_request_tokens`, `src_response_tokens`.

Pair row `n` with corpus line `n` and fire at `t0 + offset_seconds`. The two
source token columns are the original Azure request's shape, kept so you can
weight or bucket by size if you want; they do not describe the corpus prompt.

Use this for the soak against your mock upstream, not against real providers.
Constant-rate load will not surface the queueing behaviour that burstiness does.

## `score.py`

```
python3 score.py chat_corpus_3000.jsonl results.jsonl
python3 score.py chat_corpus_3000.jsonl results.jsonl --no-exec   # skip MBPP execution
```

Two independent things happen per response, and they are worth keeping
separate in your head:

**Envelope conformance** is checked on every response regardless of whether
the model got the answer right. It asserts the required fields exist with the
right types, that `object` is `chat.completion`, that `choices[i].index`
matches its position, that `finish_reason` is one of the OpenAI enum values
rather than a leaked provider string, that a message carries either content or
tool calls, and that `usage` is present, non-zero on both sides, and adds up.
That last check is the one that catches the silent-fabrication bug where a
provider's counts get dropped and the field is emitted as zeros. A response
can be perfectly correct and still be malformed; the report counts those
separately.

**Answer grading** applies the suite's checker. Numeric grading looks for the
`#### <number>` marker first and falls back to the last number in the reply.
Letter grading accepts a bare letter or a short "the answer is C" wrapper.
MBPP grading extracts the fenced block and runs the reference asserts in a
subprocess with a 10-second timeout. Run that in a container, not on your
laptop, since it executes model-generated code.

The report breaks down by provider and by provider-plus-suite, which is what
you actually want for routing work: a per-provider aggregate hides the fact
that one provider wins on math and loses on commonsense, and that split is
exactly the signal the bandit is supposed to find.

### Results format the scorer expects

```json
{"id": "gsm8k-0417", "provider": "deepseek", "status": 200,
 "latency_ms": 812, "ttft_ms": 210,
 "response": { ...OpenAI chat.completion object... }, "error": null}
```

For streamed requests, reassemble the deltas into a normal completion object
before writing the line, so both paths score through identical code. Reassembly checks transport structure. Even at temperature zero, separate live
provider calls can produce different text; a difference alone does not prove a
translation defect. Byte-for-byte stream/sync parity requires a deterministic
upstream fixture or a captured upstream response.

## What this corpus is not for

It will not tell you your gateway's overhead. 3000 real provider calls measure
the providers, whose variance is an order of magnitude larger than yours. Point
the load generator and the arrival trace at a mock upstream for that, and keep
these 3000 for correctness and routing quality, which are the two questions
that genuinely need a real model on the other end.

---

# Running it: `run.py`

The corpus is the input and `score.py` is the output. `run.py` is the loop in
between: it sends requests through the gateway, reassembles streams, reads
`X-Decision-Id`, grades inline, and posts the grade back to `/v1/feedback`.

## Two modes, and the order matters

**BAKEOFF first.** Every request goes to one named model; run it once per
provider.

```
export POINTSMAN_KEY=pointsman_test_...
python3 run.py --mode bakeoff --model deepseek-chat --sample 150 --out ds.jsonl
python3 run.py --mode bakeoff --model grok-4.3      --sample 150 --out grok.jsonl
python3 run.py --mode bakeoff --model kimi-k2.6     --sample 150 --out kimi.jsonl
```

This establishes GROUND TRUTH: which provider is actually better, per suite.
**Without it you cannot read the bandit run.** If the bandit converges on
DeepSeek, is that correct or lucky? Only the bake-off knows. `--sample 150`
takes 150 per suite, seeded, so a rerun matches: 600 requests per provider
rather than 3000, which is enough to rank them and cheap enough to do three
times.

**BANDIT second**, on the full corpus, with the loop closed.

```
python3 run.py --mode bandit --model test-group --out bandit.jsonl
```

## The bandit-mode prerequisite

The gateway routes by GROUP, and groups are boot config. Before the bandit run,
the three models must sit in one group with the bandit strategy, and the
gateway must be restarted for it. The demo injects its group through
`SPRING_APPLICATION_JSON`; check the exact key against your own routing config
rather than copying blind.

**Then verify before committing to 3000 requests:** send one request to the
group and confirm the response carries `X-Decision-Id`. With a single-model
group it did not appear, because the strategy fell through to `priority` with
nothing to choose between. If it is still absent with three models, the
feedback loop cannot close and the run measures nothing about learning.

`run.py` counts responses with no decision id and says so at the end, so a
misconfigured run reports itself rather than producing a plausible-looking
file. That check exists because a measurement that quietly measures the wrong
thing has already happened once on this project.

## Options worth knowing

| flag | why |
|---|---|
| `--sample N` | N per suite, seeded. The bake-off does not need all 3000. |
| `--suites gsm8k,mmlu` | subset. Useful for a cheap wiring check first. |
| `--rps 2.0` | pacing. Several providers cap low on trial tiers; a rate-limit storm is not a bandit result. |
| `--grade-code` | grade MBPP inline. Executes model-generated code. Container only. |
| `--no-feedback` | bandit mode without posting grades. Measures nothing; for checking the wiring. |

The legacy `run.py` resumes by skipping IDs already present, including failed
requests. Its stream parser and feedback counting have known measurement limits;
use `validate_live.py` for launch contract evidence. That runner preserves each
attempt in a new output file and stops after a configurable failure threshold.

## Before the first real run

**Freeze the graders.** `grade_numeric` looks for the `####` marker and falls
back to the last number; `grade_letter` accepts a bare letter or a short "the
answer is C" wrapper. Both are reasonable and both are tunable, which is
exactly why they should be settled now. Tuning a grader after seeing results is
how you prove a reward function can be made to separate anything.

**Check the task-type bucketing.** The bandit keys on (tenant, task type). If
the four suites classify as four different task types, you get four posteriors
rather than one - arguably more interesting, but the arithmetic changes. At a
0.05 exploration floor with three arms, each non-leading arm sees roughly 2.5%
of traffic: fine across gsm8k's 1000 requests, thin across mbpp's 400. Know
which case you are in before the run, not after.

**Watch the Grok balance.** Grok is the priciest of the three and the run
concentrates cost there.

## The usage check is camp-aware, deliberately

`score.py` asserts `prompt + completion == total`, which is the check that
catches dropped provider counts. **Grok fails it legitimately**: its reasoning
tokens sit outside `completion_tokens` and are folded into `total_tokens`.
DeepSeek and Kimi include theirs, so their sums check out.

Rather than weaken the assertion until every vendor passes, providers in
`REASONING_OUTSIDE_COMPLETION` get a separate `REASONING_GAP` count with the
size of the gap, reported in its own column. The gap is not forgiven; it is
made visible, because the same asymmetry is a live cost undercount in the
gateway - 139 of 334 tokens missed on one measured Grok request, 41 percent.

Two of three vendors sum correctly, which is why "included" is the right
default and the set holds the exception.

## compose_ab.py: replaying the bake-off through both reward compositions

`compose_ab.py` answers a question the bake-off files can answer for free: what would the bandit
have decided under the ADDITIVE reward composition (the shipped one) versus the RATE composition
(`docs/bandit-routing-research.md` R6)?

It is a real offline replay, not a simulation of one. Every arm answered every request, so for any
request and any arm the answer, its latency and its token counts are RECORDED - full-information
offline data, which is the setting an offline replay is actually valid in. The script samples an
arm per request from a live Thompson posterior, grades the sampled arm's recorded answer with
`score.py`'s own graders, composes the reward from its recorded latency, tokens and correctness,
and updates. Same corpus order, same seed, same exploration floor, same weights, same prices. The
ONLY difference between the two runs is the composition.

```
python3 compose_ab.py --no-exec --seeds 12          # the comparison, averaged over 12 seeds
python3 compose_ab.py --no-exec --seed 7            # one seed, with per-suite posteriors printed
python3 compose_ab.py --no-exec --suite mmlu        # one suite, where the quality spread is widest
python3 compose_ab.py --no-exec --key-map run-py      # run.py's current mapping
python3 compose_ab.py --no-exec --key-map merged-chat # the PRE-SPLIT mapping that inverted
python3 compose_ab.py --no-exec --key-map single      # no hint at all: everything in one posterior
python3 compose_ab.py --no-exec --no-feedback       # no ratings and no judge: the DEFAULT config
python3 compose_ab.py                               # with MBPP code execution (slow: ~2000 subprocesses)
python3 compose_ab.py --selftest                    # check the arithmetic against the JVM's own pins
```

**One seed is one draw.** A bandit run is a random process and a single-seed difference between
the two compositions is not a result. Use `--seeds` and read the range, which is wider than the
difference.

**`kimi.jsonl` is not used and must not be.** 559 of its 600 rows were served by `gpt-4o-mini`
through a fallback, so it records another arm's answers under Kimi's name. `kimi-rerun.jsonl` is
the clean run and is what the script loads.

**`--key-map merged-chat` is the important one.** It replays with the PRE-SPLIT mapping, in which
mmlu and hellaswag shared the `chat` key, and it reproduces the reported ranking inversion:
deepseek takes 61.3 percent of traffic and grok 5.8. That difference, not the reward composition,
is what produced the 3000-request run's posteriors.

The split has since landed - the gateway's hint vocabulary gained `knowledge` and `run.py` maps
mmlu to it - so `--key-map run-py` now gives grok 19.3 percent and ranks it first on the
`knowledge` key, correctly. `merged-chat` is kept precisely so the finding stays reproducible
after the fix rather than becoming a claim about a version nobody can run any more. The
3000-request run itself has NOT been redone, so any conclusion drawn from `bandit.jsonl` is still
about the merged mapping. See `docs/bandit-routing-research.md` R6 and the findings entry.

## build_seed.py: warm-starting the bandit from these results

`build_seed.py` turns the bake-off files into a document for the learner's `POST /policy/seed`
(R7 in `docs/bandit-routing-research.md`), so a fresh deployment does not spend thousands of
requests rediscovering what is already on disk here.

```
python3 build_seed.py --tenant <org-uuid> > seed.json
less seed.json                                    # read it before you send it
curl -sS -XPOST localhost:8081/policy/seed -H 'content-type: application/json' -d @seed.json

python3 build_seed.py --tenant <org-uuid> --composition rate    # match the gateway you are seeding
python3 build_seed.py --tenant <org-uuid> --strength 20         # a stronger prior; read the ruling first
python3 build_seed.py --tenant <org-uuid> --exec                # include MBPP (executes its asserts)
```

**Read the document before you POST it.** That is the whole reason this is a script and not
something the service does at startup: an operator decides to seed, with what data, at what
strength, and a belief nobody chose is a belief nobody can explain.

**The prior mean is a REWARD, not an accuracy.** The posterior is a belief about the composed
reward, so the script replays each arm's recorded requests through the gateway's own arithmetic
rather than using the accuracy column. Under the shipped additive composition that means the MMLU
prior ranks deepseek above grok despite grok being ten accuracy points better - which is R6's
finding arriving in the prior, faithfully. A warm start makes the bandit reach its answer sooner;
it does not make the answer different.

**`--tenant` must match what the gateway actually sends** (the org UUID for org-scoped traffic).
A prior under the wrong tenant is a prior for a workload that will never exist, and nothing will
tell you: the real key simply stays at Beta(1,1). Check `GET /admin/bandit/state` after seeding -
seeded arms report `seeded_observations` there and on the dashboard card.

**The TASK-TYPE half of the key has the same trap, and the script refuses it rather than warning.**
Keys are named after task types, not suites, because the hint vocabulary is closed: `mmlu` is not a
legal `X-Task-Type` value, so a key named `T:mmlu` could never be produced by a real request. The
default `--key-map run-py` emits `knowledge`, `chat`, `reasoning` and `code`, which is what
`run.py` sends; any map that would produce a value outside the vocabulary exits non-zero instead
of writing a document that seeds nothing.
