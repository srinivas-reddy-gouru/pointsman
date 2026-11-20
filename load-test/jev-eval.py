#!/usr/bin/env python3
"""OFFLINE JEV EVALUATION: current routing vs explicit hints vs Jev classification, FAKE TRANSPORT ONLY.

Spec: jev-eval-spec.v1.json. Cases: JSON lines, one labeled case per line (see jev-eval-cases.example.jsonl
for the shape - that file is a SYNTHETIC shape example, not a corpus). Output: results.json in --out.

WHAT THIS IS. A harness that will later carry the bounded live comparison the how-to describes. In this
batch it runs only with a deterministic fake classifier, so every number it emits is marked synthetic and
is evidence of nothing about model quality, cost savings or live qualification. It exists so the report
SHAPE - confusion, coverage, abstention, per-arm success with intervals, cost, latency, unknown-usage
exposure, dev/held-out separation, frozen-policy identity - is fixed and tested before a paid call is ever
made.

WHAT IT REFUSES. --mode live exits 2 without touching the network until the controls the spec lists exist
and a spend cap is approved. A spec with a blank dataset identity, license or provenance exits 2. A case id
in both splits exits 2. No prompt text is read, built or exported: cases carry labels and per-model synthetic
outcomes, never conversations.
"""
import argparse, hashlib, json, math, os, sys, time

REQUIRED_DATASET_FIELDS = ("identity", "license", "provenance")
FAKE_INPUT_TOKENS = 0   # the fake transport reports no usage: nothing is known, so nothing is counted


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def load_spec(path):
    with open(path) as f:
        spec = json.load(f)
    if spec.get("spec_version") != "jev-eval-v1":
        raise SystemExit("spec_version must be jev-eval-v1")
    ds = spec.get("dataset", {})
    for field in REQUIRED_DATASET_FIELDS:
        value = ds.get(field, "")
        if not isinstance(value, str) or not value.strip() or value.startswith("REQUIRED"):
            raise SystemExit(f"dataset.{field} is required: the spec ships a placeholder, and a run must name its corpus")
    policy = spec.get("policy", {})
    if not policy.get("candidates"):
        raise SystemExit("policy.candidates must name the models the arms choose among")
    return spec


def load_cases(path, tasks=None):
    cases, seen = [], {}
    with open(path) as f:
        for n, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            case = json.loads(line)
            for key in ("id", "split", "stratum", "label", "outcomes"):
                if key not in case:
                    raise SystemExit(f"case line {n}: missing {key}")
            if case["split"] not in ("dev", "held_out"):
                raise SystemExit(f"case {case['id']}: split must be dev or held_out")
            if tasks is not None and case["label"] not in tasks:
                raise SystemExit(f"case {case['id']}: label {case['label']!r} is not in the classifier's task vocabulary")
            if case["id"] in seen:
                raise SystemExit(f"case {case['id']}: appears twice (splits {seen[case['id']]} and {case['split']}); a case lives in exactly one split")
            seen[case["id"]] = case["split"]
            cases.append(case)
    if not cases:
        raise SystemExit("no cases")
    return cases


class FakeClassifier:
    """Deterministic from (seed, case id). Marks itself synthetic. Never contacts anything."""

    def __init__(self, spec, seed):
        self.tasks = [t for t in spec["classifier"]["tasks"]]
        self.minimum_confidence = float(spec["classifier"]["minimum_confidence"])
        self.seed = seed
        self.invocations = 0      # every entry, like pointsman.jev.invocations
        self.admitted_calls = 0   # entries that would reach the wire, like pointsman.jev.calls

    def classify(self, case):
        self.invocations += 1
        if case.get("tools"):
            return {"outcome": "skipped", "reason": "tools_declared", "task": None, "confidence": None, "synthetic": True}
        if case.get("supported") is False:
            return {"outcome": "skipped", "reason": "unsupported_context", "task": None, "confidence": None, "synthetic": True}
        self.admitted_calls += 1
        digest = hashlib.sha256(f"{self.seed}:{case['id']}".encode()).digest()
        roll, conf_byte = digest[0] / 255.0, digest[1] / 255.0
        label = case["label"]
        # 80% the label, 20% a deterministic neighbour - a confusion the report must be able to show
        task = label if roll < 0.8 or label not in self.tasks else self.tasks[(self.tasks.index(label) + 1 + digest[2] % (len(self.tasks) - 1)) % len(self.tasks)]
        confidence = round(0.5 + 0.5 * conf_byte, 4)
        if task == "unknown":
            return {"outcome": "abstained", "reason": "unknown_task", "task": task, "confidence": confidence, "synthetic": True}
        if confidence < self.minimum_confidence:
            return {"outcome": "abstained", "reason": "low_confidence", "task": task, "confidence": confidence, "synthetic": True}
        return {"outcome": "classified", "reason": "classified", "task": task, "confidence": confidence, "synthetic": True}


def pick(rankings, task, candidates):
    """The gateway's rule: first ranked model that is also a candidate, else the first candidate. Never outside."""
    for model in rankings.get(task, []) if task else []:
        if model in candidates:
            return model, "ranked" if model != candidates[0] else "first"
    return candidates[0], "first"


def wilson(successes, n, z=1.96):
    if n == 0:
        return None
    p = successes / n
    denom = 1 + z * z / n
    centre = (p + z * z / (2 * n)) / denom
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    return {"method": "wilson-95", "low": round(max(0.0, centre - half), 4), "high": round(min(1.0, centre + half), 4), "n": n}


def percentile(values, q):
    if not values:
        return None
    s = sorted(values)
    k = (len(s) - 1) * q
    lo, hi = math.floor(k), math.ceil(k)
    return s[lo] if lo == hi else s[lo] + (s[hi] - s[lo]) * (k - lo)


def evaluate(spec, cases, seed):
    policy = spec["policy"]
    candidates = list(policy["candidates"])
    rankings = policy.get("rankings", {})
    tasks = spec["classifier"]["tasks"]
    classifier = FakeClassifier(spec, seed)
    hint_calls = 0
    by_split = {}
    for case in cases:
        split = by_split.setdefault(case["split"], {"n": 0, "arms": {}, "confusion": {}, "classification": {"classified": 0, "abstained": 0, "skipped": 0}, "strata": {}})
        split["n"] += 1
        label = case["label"]
        # baseline: the first eligible candidate, no classifier
        baseline_model, _ = candidates[0], "first"
        # hint: the label IS the hint (a validated X-Task-Type), applied to the ranking; no classifier call
        hint_task = label if label in tasks and label != "unknown" else None
        hint_model, _ = pick(rankings, hint_task, candidates)
        # jev: the fake classifier's task, applied to the ranking; skips and abstentions fall to the first
        verdict = classifier.classify(case)
        split["classification"][verdict["outcome"]] += 1
        jev_task = verdict["task"] if verdict["outcome"] == "classified" else None
        jev_model, effect = pick(rankings, jev_task, candidates)
        if verdict["task"] is not None:
            row = split["confusion"].setdefault(label, {})
            row[verdict["task"]] = row.get(verdict["task"], 0) + 1
        for arm, model in (("baseline", baseline_model), ("hint", hint_model), ("jev", jev_model)):
            out = case["outcomes"].get(model)
            if out is None:
                raise SystemExit(f"case {case['id']}: no synthetic outcome for {model}")
            a = split["arms"].setdefault(arm, {"successes": 0, "cost_usd": 0.0, "latencies_ms": [], "moved_off_first": 0})
            a["successes"] += 1 if out["success"] else 0
            a["cost_usd"] += float(out["cost_usd"])
            a["latencies_ms"].append(float(out["latency_ms"]))
            if arm == "jev" and effect == "ranked":
                a["moved_off_first"] += 1
        st = split["strata"].setdefault(case["stratum"], {"n": 0, "jev_success": 0, "baseline_success": 0})
        st["n"] += 1
        st["jev_success"] += 1 if case["outcomes"][jev_model]["success"] else 0
        st["baseline_success"] += 1 if case["outcomes"][baseline_model]["success"] else 0
    frozen = bool(policy.get("frozen"))
    report = {}
    for name, split in by_split.items():
        arms = {}
        for arm, a in split["arms"].items():
            n = split["n"]
            arms[arm] = {
                "task_success_rate": round(a["successes"] / n, 4),
                "task_success_interval": wilson(a["successes"], n),
                "cost_usd_total": round(a["cost_usd"], 6),
                "cost_usd_per_case": round(a["cost_usd"] / n, 6),
                "latency_ms_p50": percentile(a["latencies_ms"], 0.5),
                "latency_ms_p95": percentile(a["latencies_ms"], 0.95),
                **({"decisions_moved_off_first": a["moved_off_first"]} if arm == "jev" else {}),
            }
        c = split["classification"]
        report[name] = {
            "cases": split["n"],
            "held_out_valid": (name != "held_out") or frozen,
            "coverage": round(c["classified"] / split["n"], 4),
            "abstention_rate": round(c["abstained"] / split["n"], 4),
            "skip_rate": round(c["skipped"] / split["n"], 4),
            "confusion": split["confusion"],
            "arms": arms,
            "strata": split["strata"],
        }
    return report, (classifier.invocations, classifier.admitted_calls), hint_calls


LIVE_REQUIRED_HEADERS = ("x-provider-model", "x-pointsman-request-id")


def live_observation(case_id, status, headers, success=None):
    """THE ONLY SOURCE OF A LIVE ARM'S SERVED MODEL: the gateway's response headers.

    Fake mode scores arms with pick(), a Python restatement of the gateway's rule, which is fine for a fake
    transport and wrong for a live claim: a live comparison must measure what the Java route actually served
    (fallbacks, health, budget and affinity included). So a live observation is built from the response and
    nothing else, and summarize_live never calls pick(). A response that does not name its served model is
    refused, never filled in from a local ranking (quality-guarded routing S1).
    """
    lower = {str(k).lower(): v for k, v in (headers or {}).items()}
    missing = [h for h in LIVE_REQUIRED_HEADERS if not lower.get(h)]
    if missing:
        raise SystemExit(f"case {case_id}: gateway response lacks {missing}; a live arm must report the model the "
                         "gateway served, not one a local simulation would have chosen")
    return {"case": case_id, "status": int(status), "served_model": lower["x-provider-model"],
            "request_id": lower["x-pointsman-request-id"], "success": success, "source": "gateway"}


def summarize_live(observations):
    """Per served model: count and labelled success, from gateway observations only."""
    out = {}
    for o in observations:
        if o.get("source") != "gateway":
            raise SystemExit(f"case {o.get('case')}: not a gateway observation")
        cell = out.setdefault(o["served_model"], {"n": 0, "labelled": 0, "success": 0})
        cell["n"] += 1
        if o["success"] is not None:
            cell["labelled"] += 1
            cell["success"] += 1 if o["success"] else 0
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--spec", required=True)
    ap.add_argument("--cases", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--mode", choices=("fake", "live"), default="fake")
    ap.add_argument("--seed", type=int, default=1)
    args = ap.parse_args(argv)
    if args.mode == "live":
        print("live mode is NOT implemented in this batch: it requires the controls listed under live_mode.required_controls "
              "in the spec (operator credential reference, max calls, max input tokens, max spend, stop on exhaustion, "
              "unknown-charge exposure) and an approved spend cap. No network access was attempted.", file=sys.stderr)
        return 2
    spec = load_spec(args.spec)
    cases = load_cases(args.cases, spec["classifier"]["tasks"])
    report, (invocations, admitted_calls), hint_calls = evaluate(spec, cases, args.seed)
    os.makedirs(args.out, exist_ok=True)
    result = {
        "evidence_class": "synthetic-fake-transport",
        "synthetic": True,
        "claim": "NONE. Fake deterministic classifier; no model quality, cost saving or live qualification is shown.",
        "limits": spec.get("limits", []),
        "mode": args.mode,
        "seed": args.seed,
        "spec_version": spec["spec_version"],
        "spec_sha256": sha256_file(args.spec),
        "cases_sha256": sha256_file(args.cases),
        "policy_sha256": hashlib.sha256(json.dumps(spec["policy"], sort_keys=True).encode()).hexdigest(),
        "policy_frozen": bool(spec["policy"].get("frozen")),
        "classifier": {"model": spec["classifier"]["model"], "question_version": spec["classifier"]["question_version"],
                       "minimum_confidence": spec["classifier"]["minimum_confidence"], "transport": "fake"},
        "dataset": {k: spec["dataset"][k] for k in REQUIRED_DATASET_FIELDS},
        "calls": {"fake_classifier_invocations": invocations, "fake_classifier_admitted_calls": admitted_calls,
                  "hint_arm_classifier_calls": hint_calls, "live_calls": 0, "paid_calls": 0},
        "classification_cost": {"input_tokens": FAKE_INPUT_TOKENS, "usd": None,
                                "note": "fake transport reports no usage; unknown is reported as unknown, never as zero"},
        "unknown_usage_calls": 0,
        "uncertain_charges": "not measurable in fake mode; every live call without reported usage must be listed here",
        "splits": report,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }
    with open(os.path.join(args.out, "results.json"), "w") as f:
        json.dump(result, f, indent=2, sort_keys=True)
    print(json.dumps({"evidence_class": result["evidence_class"], "splits": {k: v["cases"] for k, v in report.items()},
                      "fake_classifier_invocations": invocations, "fake_classifier_admitted_calls": admitted_calls}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
