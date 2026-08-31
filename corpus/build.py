#!/usr/bin/env python3
"""Assemble a 3000-request chat-completions corpus with machine-checkable ground truth."""
import csv, glob, json, os, random, re, sys

random.seed(20260823)
OUT = "/mnt/user-data/outputs"
os.makedirs(OUT, exist_ok=True)

GSM_SUFFIX = ("\n\nSolve this step by step. End your reply with the final numeric "
              "answer on its own last line, in exactly this form:\n#### <number>")
MC_SUFFIX = "\n\nAnswer with a single letter (A, B, C, or D) and nothing else."
MBPP_SUFFIX = ("\n\nWrite the Python function. Return only the code inside a single "
               "```python fenced block, with no explanation.")

records = []


def body(prompt, max_tokens):
    return {
        "model": "{{MODEL}}",
        "messages": [{"role": "user", "content": prompt}],
        "max_tokens": max_tokens,
        "temperature": 0,
    }


# ---------- GSM8K: 1000, numeric exact match ----------
rows = [json.loads(l) for l in open("gsm8k_test.jsonl")]
random.shuffle(rows)
for i, r in enumerate(rows[:1000]):
    gold = r["answer"].split("####")[-1].strip().replace(",", "")
    records.append({
        "id": f"gsm8k-{i:04d}",
        "suite": "gsm8k",
        "check": {"type": "numeric_exact", "expected": gold},
        "body": body(r["question"] + GSM_SUFFIX, 640),
    })

# ---------- MMLU: 1000, stratified over 57 subjects, letter match ----------
pool = []
for path in sorted(glob.glob("mmlu/*_test.csv")):
    subject = os.path.basename(path)[:-9].replace("_", " ")
    with open(path, newline="", encoding="utf-8") as fh:
        subj_rows = [r for r in csv.reader(fh) if len(r) == 6]
    random.shuffle(subj_rows)
    for r in subj_rows[:18]:          # ~18 per subject -> ~1026, trimmed below
        q, a, b, c, d, ans = r
        prompt = (f"The following is a multiple choice question about {subject}.\n\n"
                  f"{q}\nA. {a}\nB. {b}\nC. {c}\nD. {d}" + MC_SUFFIX)
        pool.append((prompt, ans.strip().upper(), subject))
random.shuffle(pool)
for i, (prompt, gold, subject) in enumerate(pool[:1000]):
    records.append({
        "id": f"mmlu-{i:04d}",
        "suite": "mmlu",
        "subject": subject,
        "check": {"type": "letter_exact", "expected": gold},
        "body": body(prompt, 16),
    })

# ---------- HellaSwag: 600, letter match ----------
rows = [json.loads(l) for l in open("hellaswag_val.jsonl")]
random.shuffle(rows)
for i, r in enumerate(rows[:600]):
    opts = r["endings"]
    lettered = "\n".join(f"{'ABCD'[j]}. {o}" for j, o in enumerate(opts))
    prompt = ("Choose the most plausible continuation of the passage.\n\n"
              f"Passage: {r['ctx']}\n\n{lettered}" + MC_SUFFIX)
    records.append({
        "id": f"hellaswag-{i:04d}",
        "suite": "hellaswag",
        "check": {"type": "letter_exact", "expected": "ABCD"[int(r["label"])]},
        "body": body(prompt, 16),
    })

# ---------- MBPP: 400, executable asserts ----------
rows = [json.loads(l) for l in open("mbpp.jsonl")]
random.shuffle(rows)
for i, r in enumerate(rows[:400]):
    prompt = r["text"] + "\n\nYour function must satisfy:\n" + "\n".join(r["test_list"]) + MBPP_SUFFIX
    records.append({
        "id": f"mbpp-{i:04d}",
        "suite": "mbpp",
        "check": {"type": "python_asserts", "asserts": r["test_list"],
                  "setup": r.get("test_setup_code", "")},
        "body": body(prompt, 768),
    })

# ---------- interleave, assign stream flag 50/50 within each suite ----------
random.shuffle(records)
by_suite = {}
for rec in records:
    by_suite.setdefault(rec["suite"], []).append(rec)
for suite, group in by_suite.items():
    for n, rec in enumerate(group):
        rec["stream"] = (n % 2 == 1)
        if rec["stream"]:
            rec["body"]["stream"] = True

random.shuffle(records)
with open(f"{OUT}/chat_corpus_3000.jsonl", "w") as fh:
    for rec in records:
        fh.write(json.dumps(rec, ensure_ascii=False) + "\n")

# ---------- arrival trace: 3000 offsets from BurstGPT ----------
with open("burstgpt.csv") as fh:
    rdr = csv.DictReader(fh)
    trace = []
    for row in rdr:
        trace.append((int(row["Timestamp"]), int(row["Request tokens"]), int(row["Response tokens"])))
        if len(trace) > 400000:
            break
# take a contiguous 3000-request window from a busy stretch
start = 120000
window = trace[start:start + 3000]
t0 = window[0][0]
with open(f"{OUT}/arrivals_burstgpt_3000.csv", "w", newline="") as fh:
    w = csv.writer(fh)
    w.writerow(["seq", "offset_seconds", "src_request_tokens", "src_response_tokens"])
    for n, (ts, rq, rs) in enumerate(window):
        w.writerow([n, ts - t0, rq, rs])

span = window[-1][0] - t0
print(f"corpus: {len(records)} requests")
for suite, group in sorted(by_suite.items()):
    print(f"  {suite:10s} {len(group):5d}  streamed={sum(1 for r in group if r['stream'])}")
print(f"arrival trace: 3000 requests over {span}s ({3000/max(span,1):.2f} req/s mean)")
