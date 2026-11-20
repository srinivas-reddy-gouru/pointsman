"""Predeclared qualification verdict for a live held-out run (adaptive-evaluation plan, section 4) - contract v2.

The live runner reports; it never qualifies (``"qualification": "none"``). This module is the separate, frozen decision.
It reads the runner's COMPLETE artifact bundle (``journal.jsonl`` and ``results.json``), the frozen corpus and a frozen
verdict spec, and returns PASS / FAIL / INCOMPLETE per candidate arm with every measured value. Nothing here calls a
provider; every threshold comes from the spec, written and hashed before the held-out run.

v2 (7 October 2026, review 36) replaces v1 (`8447b694`, source sha256 537fecc7...), which falsely qualified incomplete
evidence: a candidate with NO settlements read as free (cost ratio 0); one shared case, or seven missing latencies,
still passed; and identical outcomes gave a zero-width quality interval. v1's results are superseded development
evidence; ``evidence/evaluator/v1-false-pass-reproduction.txt`` keeps the reproduction.

EVIDENCE CONTRACT - any breach makes EVERY arm INCOMPLETE, never PASS:
  identity   ``results.json`` identity and the journal header equal the spec's frozen identity (permit, spec, corpus,
             evaluator, candidate commit and tree, stage ``held_out``, envelope digest); the corpus file's sha256 equals it.
  population the frozen corpus's held-out cases are exactly the declared population: per stratum the declared size, every
             case a reference (quality-measuring) grader. Every declared arm has exactly one case_result per population
             case and none outside it; split, stratum, grader kind and measures_quality match the corpus; attempts equals
             the reserves journalled for that (arm, case).
  closure    ``results.json`` status COMPLETE, no stop reasons, finished == planned == arms x population, no overruns;
             no ``stop`` or ``envelope_changed`` record; no held-out feedback.
  accounting every reserve has a unique attempt id ``<arm>:<case>:<n>`` (n = 1, 2, ... per pair), positive integer micros
             and non-negative integer tokens; every reserve settles EXACTLY ONCE, after it, with integer actual (or null)
             and unknown >= 0 whose sum stays within the reservation. A reserve without a settle is UNRESOLVED exposure,
             never zero cost; a duplicate or orphan settle is a contract breach (the runner's ledger journals a settle
             only once).
  results    ``class`` is a string; class ``ok`` carries a boolean graded_pass, any other class a null one; latency_ms
             is a finite number >= 0 on every case_result.

RULES per candidate arm vs the baseline, over the WHOLE population (no survivor selection):
  quality   per stratum, paired binary outcomes (a case passes only with class ok and graded_pass true; a service
            failure is a quality failure). Non-inferiority H0: p_arm - p_base <= -M against H1: > -M by Tango's (1998)
            score test for paired proportions at the one-sided level alpha / family_size (Bonferroni over the DECLARED
            family), rejecting at a critical value with a worst-case size BOUND (conservative in real arithmetic, computed in
            floating point under the documented FP_ALLOWANCE; not machine-certified): the spec freezes one calibration receipt per
            stratum size (``calibrate``: boundary reduction, valid when Z is monotone in b - checked; then an interval
            upper bound covering the whole boundary, not sampled points). The verdict recomputes the receipt and refuses
            one that does not reproduce, or whose monotonicity check fails. Zero discordance gives Z = sqrt(n M / (1 - M)): a handful of
            identical pairs cannot qualify.
  cost      all-in micros per case = settled actual + unknown exposure at its full amount, every attempt (retries
            included). The ratio is CONSERVATIVE: arm all-in over the baseline's settled actual only; point <=
            cost_ratio_max and the paired-bootstrap 95th percentile <= cost_ratio_upper_max.
  latency   p95 over every population case; a case whose class is not ``ok`` counts as +infinity (it did not serve).
  failures  non-ok rate <= failure_rate_max and <= baseline rate + failure_excess_max.
  exposure  the arm's unknown exposure == 0. The baseline's is reported; the cost rule already treats it adversely.
  receipts  a declared quality arm: every served result carries ``X-Quality-Route`` under the frozen policy version (else
            INCOMPLETE), and the promoted policy document the runner saved (``quality-policy.json``, its sha256 in the
            journal) must be present; a ``qualified`` answer must come from the profile's qualified set and a
            ``baseline`` one from its baseline chain - otherwise, like any ``outside`` state, a FAIL (a boundary breach).
            This validates the disclosure against the policy; it does NOT verify the signed X-Quality-Receipt; the qualified / baseline(+reason) mix is
            reported, so "served by the declared baseline because nothing qualified" is visible, never silently counted.
The cheap-wins guard is structural: an arm that meets cost but not quality FAILS. A quality FAIL is labelled
``observed_degradation`` (point estimate below -M) or ``insufficient_evidence`` (the data cannot exclude it)."""
from __future__ import annotations

import hashlib
import json
import math
import random
import re
from collections import Counter, defaultdict
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path
from statistics import NormalDist
from typing import Any

from .live_contract import REFERENCE_GRADERS

SPEC_SCHEMA = "pointsman.live-verdict/v2"
METHOD = "tango-1998-paired-score-noninferiority"
IDENTITY_KEYS = ("permit_sha256", "spec_sha256", "corpus_sha256", "evaluator_sha256", "candidate_commit",
                 "candidate_tree", "stage", "envelope_sha256")
SPEC_KEYS = {"schema", "method", "identity", "baseline_arm", "candidate_arms", "comparator_arms", "regime", "population",
             "family_size", "alpha", "quality_margin", "cost_ratio_max", "cost_ratio_upper_max", "latency_p95_ratio_max",
             "failure_rate_max", "failure_excess_max", "bootstrap_samples", "bootstrap_seed", "quality_arms",
             "quality_policy_version", "calibration"}
DOOR_REFUSALS = frozenset({400, 401, 403, 404, 413, 415, 422})   # the only statuses a spec may declare zero-exposure
JOURNAL_TYPES = {"header", "reserve", "settle", "attempt_evidence", "case_result", "feedback", "stop", "envelope_changed",
                 "quality_policy", "learner_state", "order", "isolation", "isolation_check"}


class VerdictSpecError(ValueError):
    pass


@dataclass(frozen=True)
class VerdictSpec:
    identity: dict[str, str]
    baseline_arm: str
    candidate_arms: tuple[str, ...]
    comparator_arms: tuple[str, ...]
    regime: str
    population: dict[str, int]
    family_size: int
    alpha: float
    quality_margin: float
    cost_ratio_max: float
    cost_ratio_upper_max: float
    latency_p95_ratio_max: float
    failure_rate_max: float
    failure_excess_max: float
    bootstrap_samples: int
    bootstrap_seed: int
    quality_arms: tuple[str, ...] = ()
    quality_policy_version: int | None = None
    calibration: tuple[dict[str, Any], ...] = ()
    # campaign 61: an ABSOLUTE accuracy floor, a gate separate from the paired margin (a weak baseline does not waive
    # it). Optional; when set, every candidate arm needs the one-sided (1 - alpha) Clopper-Pearson LOWER bound of its
    # graded pass rate over the whole frozen population to be >= this floor.
    accuracy_floor: float | None = None

    @property
    def arms(self) -> tuple[str, ...]:
        return (self.baseline_arm, *self.candidate_arms, *self.comparator_arms)


def _finite(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def _int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def parse_spec(doc: Any) -> VerdictSpec:
    if not isinstance(doc, dict) or set(doc) - {"accuracy_floor"} != SPEC_KEYS or doc.get("schema") != SPEC_SCHEMA:
        raise VerdictSpecError(f"verdict spec must be exactly {sorted(SPEC_KEYS)} with schema {SPEC_SCHEMA}")
    if doc["method"] != METHOD:
        raise VerdictSpecError(f"method must be {METHOD}")
    ident = doc["identity"]
    if not isinstance(ident, dict) or set(ident) != set(IDENTITY_KEYS) or not all(isinstance(ident[k], str) and ident[k]
                                                                                   for k in IDENTITY_KEYS):
        raise VerdictSpecError(f"identity must name exactly {list(IDENTITY_KEYS)}")
    if ident["stage"] != "held_out":
        raise VerdictSpecError("a qualification verdict reads a held_out stage only")
    cand, comp = doc["candidate_arms"], doc["comparator_arms"]
    if not (isinstance(cand, list) and cand and isinstance(comp, list) and isinstance(doc["baseline_arm"], str)):
        raise VerdictSpecError("baseline_arm, candidate_arms (non-empty) and comparator_arms are required")
    every = [doc["baseline_arm"], *cand, *comp]
    if len(set(every)) != len(every) or not all(isinstance(a, str) and a for a in every):
        raise VerdictSpecError("arm names must be distinct non-empty strings")
    pop = doc["population"]
    if not (isinstance(pop, dict) and pop and all(isinstance(k, str) and _int(v) and v > 0 for k, v in pop.items())):
        raise VerdictSpecError("population must declare a positive case count per stratum")
    if not (_int(doc["family_size"]) and doc["family_size"] >= len(pop) * len(cand)):
        raise VerdictSpecError("family_size must be an integer >= strata x candidate arms (the declared comparisons)")
    for k in ("alpha", "failure_rate_max", "failure_excess_max"):
        if not (_finite(doc[k]) and 0 <= doc[k] < 1):
            raise VerdictSpecError(f"{k} must be in [0, 1)")
    if not (_finite(doc["alpha"]) and doc["alpha"] > 0):
        raise VerdictSpecError("alpha must be > 0")
    if not (_finite(doc["quality_margin"]) and 0 < doc["quality_margin"] < 1):
        raise VerdictSpecError("quality_margin must be in (0, 1): a zero margin has no score-test variance at the boundary")
    for k in ("cost_ratio_max", "cost_ratio_upper_max", "latency_p95_ratio_max"):
        if not (_finite(doc[k]) and doc[k] > 0):
            raise VerdictSpecError(f"{k} must be > 0")
    if not (_int(doc["bootstrap_samples"]) and 2000 <= doc["bootstrap_samples"] <= 100_000):
        raise VerdictSpecError("bootstrap_samples must be an integer in [2000, 100000]")
    if not _int(doc["bootstrap_seed"]):
        raise VerdictSpecError("bootstrap_seed must be an integer")
    cal = doc["calibration"]
    level = doc["alpha"] / doc["family_size"]
    sizes = set(pop.values())
    if not (isinstance(cal, list) and all(isinstance(r, dict) and set(r) == {"n", "margin", "level", "intervals",
                                                                              "z_critical"} for r in cal)):
        raise VerdictSpecError("calibration must list receipts {n, margin, level, intervals, z_critical}")
    if sorted(r["n"] for r in cal) != sorted(sizes) or any(r["margin"] != doc["quality_margin"] or r["level"] != level
                                                           for r in cal):
        raise VerdictSpecError("calibration needs exactly one receipt per declared stratum size, at the spec's margin and "
                               "family level (alpha / family_size), frozen before the run")
    qa, qv = doc["quality_arms"], doc["quality_policy_version"]
    if not (isinstance(qa, list) and len(set(qa)) == len(qa) and set(qa) <= set(cand) | set(comp)):
        raise VerdictSpecError("quality_arms must name distinct candidate or comparator arms")
    if bool(qa) != (_int(qv) and qv > 0):
        raise VerdictSpecError("quality_policy_version is the promoted policy the quality arms were served under: a "
                               "positive integer exactly when quality_arms is non-empty, null otherwise")
    floor = doc.get("accuracy_floor")
    if floor is not None and not (_finite(floor) and 0 < floor < 1):
        raise VerdictSpecError("accuracy_floor must be in (0, 1) when set")
    return VerdictSpec(dict(ident), doc["baseline_arm"], tuple(cand), tuple(comp), str(doc["regime"]), dict(pop),
                       doc["family_size"], float(doc["alpha"]), float(doc["quality_margin"]), float(doc["cost_ratio_max"]),
                       float(doc["cost_ratio_upper_max"]), float(doc["latency_p95_ratio_max"]),
                       float(doc["failure_rate_max"]), float(doc["failure_excess_max"]), doc["bootstrap_samples"],
                       doc["bootstrap_seed"], tuple(qa), qv, tuple(cal),
                       None if floor is None else float(floor))


def cp_lower_one_sided(k: int, n: int, alpha: float) -> float:
    """The exact one-sided (1 - alpha) Clopper-Pearson lower bound for k successes in n: the p with
    P(X >= k | n, p) = alpha (0 when k = 0). Bisection on the exact binomial upper tail, computed in log space."""
    if not (0 <= k <= n and n > 0 and 0 < alpha < 1):
        raise ValueError("cp_lower_one_sided needs 0 <= k <= n, n > 0 and 0 < alpha < 1")
    if k == 0:
        return 0.0

    def upper_tail(p: float) -> float:
        lp, lq = math.log(p), math.log1p(-p)
        terms = [math.lgamma(n + 1) - math.lgamma(j + 1) - math.lgamma(n - j + 1) + j * lp + (n - j) * lq
                 for j in range(k, n + 1)]
        m = max(terms)
        return math.exp(m) * sum(math.exp(t - m) for t in terms)

    lo, hi = 0.0, 1.0
    for _ in range(80):                      # the tail is increasing in p; 80 halvings reach machine precision
        mid = (lo + hi) / 2
        if mid <= 0.0 or mid >= 1.0:
            break
        if upper_tail(mid) < alpha:
            lo = mid
        else:
            hi = mid
    return lo


# ── the statistics ──────────────────────────────────────────────────────────────────────────────────────

def tango_z(b: int, c: int, n: int, margin: float) -> float:
    """Tango's score statistic for H0: p12 - p21 = -margin (b counts p12 = arm pass & base fail, c counts p21)."""
    d0 = -margin
    a = 2 * n
    bb = -b - c + (2 * n - b + c) * d0
    cc = -c * d0 * (1 - d0)
    p21 = (-bb + math.sqrt(max(bb * bb - 4 * a * cc, 0.0))) / (2 * a)
    var = n * (2 * p21 + d0 * (1 - d0))
    return (b - c - n * d0) / math.sqrt(var)


def exact_boundary_size(n: int, p21: float, margin: float, level: float) -> float:
    """The test's exact rejection probability at the H0 boundary p12 = p21 - margin (trinomial enumeration)."""
    return exact_rejection(n, p21 - margin, p21, margin, level)


def exact_rejection(n: int, p12: float, p21: float, margin: float, level: float) -> float:
    """P(the test qualifies) when the true discordant probabilities are p12 (arm-only pass) and p21 (baseline-only
    pass): the SIZE at the boundary, the POWER elsewhere. Exact trinomial enumeration, no normal approximation."""
    if p12 < 0 or p21 < 0 or p12 + p21 > 1:
        raise ValueError("p12, p21 >= 0 and p12 + p21 <= 1 are required")
    zc = NormalDist().inv_cdf(1 - level)
    total = 0.0
    lg = math.lgamma
    for b in range(n + 1):
        for c in range(n + 1 - b):
            k = n - b - c
            if (b and p12 == 0) or (k and p12 + p21 == 1):
                continue
            lp = lg(n + 1) - lg(b + 1) - lg(c + 1) - lg(k + 1) + (b * math.log(p12) if b else 0.0) \
                + (c * math.log(p21) if c else 0.0) + (k * math.log(1 - p12 - p21) if k else 0.0)
            if tango_z(b, c, n, margin) >= zc:
                total += math.exp(lp)
    return total


def required_pairs(p12: float, p21: float, margin: float, level: float, power: float, n_max: int = 20_000) -> int | None:
    """The smallest n whose EXACT power is >= power under the assumed truth (p12, p21); None if none up to n_max. The
    search starts from the normal-approximation size and verifies exactly, stepping until the exact power holds."""
    if not 0 < power < 1:
        raise ValueError("power must be in (0, 1)")
    d = p12 - p21
    if d + margin <= 0:
        return None                                  # the assumed truth is itself at or below the margin
    za, zb = NormalDist().inv_cdf(1 - level), NormalDist().inv_cdf(power)
    psi = p12 + p21
    n = max(2, int(((za + zb) ** 2) * max(psi - d * d, 1e-9) / (d + margin) ** 2 * 0.8))
    step = max(1, n // 50)
    while n <= n_max and exact_rejection(n, p12, p21, margin, level) < power:
        n += step
    if n > n_max:
        return None
    while n > 2 and exact_rejection(n - 1, p12, p21, margin, level) >= power:
        n -= 1
    return n


CALIBRATION_SCHEMA = "pointsman.tango-calibration/v2"
CALIBRATION_N_MAX = 4000          # bounds memory: the support has (n+1)(n+2)/2 points (~8M at 4000, a few arrays of it)
# Floating-point allowance on the bound (review 40). The construction is conservative in REAL arithmetic; the computed sum
# carries rounding: each term exp(log C + b log p12 + c log p21 + k log q) has relative error about |log term| x few u
# (u = 1.1e-16; |log term| <= ~1e5 for n <= CALIBRATION_N_MAX, so <= ~5e-11), and a cumulative sum of N <= 8.0e6
# non-negative terms adds at most (N - 1) u ~ 9e-10 relative; terms below ~1e-308 underflow to 0 (an absolute error under
# N x 1e-308). The total stays under ~1e-9 relative on the supported domain; the threshold requires bound x (1 + 1e-6) <=
# level, a thousand-fold margin over that estimate. This is a documented numerical allowance, NOT a machine-certified
# (interval-arithmetic) bound.
FP_ALLOWANCE = 1e-6
CALIBRATION_INTERVALS = 2000      # equal intervals covering the composite null's boundary (a bound, not samples)


def _support(n: int, margin: float) -> tuple[Any, Any, Any]:
    import numpy as np
    b, c = np.triu_indices(n + 1)                          # b <= c pairs ...
    b, c = np.concatenate([b, c[b != c]]), np.concatenate([c, b[b != c]])   # ... and their mirrors
    keep = b + c <= n
    b, c = b[keep].astype(np.float64), c[keep].astype(np.float64)
    z = _z_of(b, c, n, margin)              # the ONE statistic computation: calibration and verdict membership share it
    order = np.argsort(-z, kind="stable")
    return b[order], c[order], z[order]


def _log_pmf(n: int, b: Any, c: Any, p12: float, p21: float) -> Any:
    from math import lgamma

    import numpy as np
    lf = np.array([lgamma(k + 1.0) for k in range(n + 1)])
    k = n - b - c
    bi, ci, ki = b.astype(int), c.astype(int), k.astype(int)
    q = 1.0 - p12 - p21
    with np.errstate(divide="ignore", invalid="ignore"):
        t = lf[n] - lf[bi] - lf[ci] - lf[ki]
        t = t + np.where(b > 0, b * np.log(p12) if p12 > 0 else -np.inf, 0.0)
        t = t + np.where(c > 0, c * np.log(p21) if p21 > 0 else -np.inf, 0.0)
        t = t + np.where(k > 0, k * np.log(q) if q > 0 else -np.inf, 0.0)
    return t


def _z_of(b: Any, c: Any, n: int, margin: float) -> Any:
    import numpy as np
    d0 = -margin
    a = 2.0 * n
    bb = -b - c + (2.0 * n - b + c) * d0
    cc = -c * d0 * (1.0 - d0)
    p21 = (-bb + np.sqrt(np.maximum(bb * bb - 4.0 * a * cc, 0.0))) / (2.0 * a)
    return (b - c - n * d0) / np.sqrt(n * (2.0 * p21 + d0 * (1.0 - d0)))


def _interval_log_terms(logc: Any, b: Any, c: Any, k: Any, lo: float, hi: float, margin: float) -> Any:
    """log of the per-term upper bound on [lo, hi] of the boundary p12 = p21 - margin: p12 and p21 at their maxima
    (hi), the tie probability at its maximum (lo). Shared by calibrate() and interval_size_bounds()."""
    import numpy as np
    p12u, p21u, qu = hi - margin, hi, 1.0 - 2.0 * lo + margin
    with np.errstate(divide="ignore", invalid="ignore"):
        return logc + np.where(b > 0, b * np.log(p12u), 0.0) + np.where(c > 0, c * np.log(p21u), 0.0) \
            + np.where(k > 0, k * np.log(qu) if qu > 0 else -np.inf, 0.0)


def _support_logc(n: int, b: Any, c: Any) -> tuple[Any, Any]:
    from math import lgamma

    import numpy as np
    lf = np.array([lgamma(k + 1.0) for k in range(n + 1)])
    k = n - b - c
    return lf[n] - lf[b.astype(int)] - lf[c.astype(int)] - lf[k.astype(int)], k


def interval_size_bounds(n: int, margin: float, z_critical: float, intervals: int) -> list[tuple[float, float, float]]:
    """(lo, hi, bound) per interval: the upper bound (real-arithmetic construction) on P(Z >= z_critical) for every p21 in [lo, hi] on the
    boundary. A test seam for the bound itself (the same term function calibrate() uses)."""
    import numpy as np
    b, c, z = _support(n, margin)
    sel = z >= z_critical
    b, c = b[sel], c[sel]
    logc, k = _support_logc(n, b, c)
    edges = np.linspace(margin, (1.0 + margin) / 2.0, intervals + 1)
    return [(float(lo), float(hi), float(np.exp(_interval_log_terms(logc, b, c, k, lo, hi, margin)).sum()))
            for lo, hi in zip(edges[:-1], edges[1:], strict=True)]


def _region_monotone(b: Any, c: Any, z: Any, z_crit: float, n: int, margin: float, zf: Any) -> bool:
    """R = {computed Z >= z_crit} is an upper set in b and a lower set in c, decided by MEMBERSHIP (no tolerance):
    (b, c) in R implies (b + 1, c) in R, and (b, c + 1) in R implies (b, c) in R, wherever b + c + 1 <= n."""
    import numpy as np
    room = b + 1 + c <= n
    inr = z >= z_crit
    up_b = zf(b[room] + 1, c[room], n, margin) >= z_crit
    up_c = zf(b[room], c[room] + 1, n, margin) >= z_crit
    return bool(np.all(~inr[room] | up_b) and np.all(~up_c | inr[room]))


def calibrate(n: int, margin: float, level: float, intervals: int | None = None) -> dict[str, Any]:
    """A critical value with a worst-case size bound (review 39), for rejection ``Z >= z_critical``. The bound is a
    conservative construction in REAL arithmetic; it is computed in IEEE double under ``FP_ALLOWANCE`` (derivation at
    its definition) and is not machine-certified (review 40).

    1. Boundary reduction. The null is {p12 - p21 <= -margin}. Moving probability from ties to arm-only passes (raising
       p12 at fixed p21) can only raise P(R) when R is an upper set in b - every support point (b, c) in R has (b+1, c)
       in R. This is CHECKED on the chosen region's actual membership (computed Z >= z_critical, no tolerance); if it
       fails, nothing is claimed (z_critical = inf). Coupling: each tie turns into an arm-only pass independently, so b
       only grows and c is unchanged. So for each p21 the worst null point is on the boundary p12 = p21 - margin,
       margin <= p21 <= (1 + margin) / 2. For p21 > (1 + margin) / 2 the null's edge is the zero-tie line
       p12 = 1 - p21 (only b + c = n occurs, b ~ Binomial(n, 1 - p21)). Z also nonincreasing in c (CHECKED) makes R on
       that line an upper set in b, so P(R) falls as p21 rises there: the edge's supremum is its corner p21 =
       (1 + margin) / 2, which the interval bound below covers. ``b_monotone`` reports both checks (b up, c down).
    2. Interval bound. On the boundary each trinomial factor is monotone in p21 (p12 and p21 rise, the tie
       probability 1 - p12 - p21 falls). On [lo, hi] every term is therefore at most
       C(n; b, c, k) (hi - margin)^b hi^c (1 - 2 lo + margin)^k. Summing those bounds over R bounds sup P(R) on the
       interval, and ``intervals`` equal intervals cover the whole boundary, endpoints included.
    ``intervals`` defaults to max(2000, ceil(20 n (hi_end - margin))): the bound's slack per interval grows like n x width.
    Only support points with Z >= normal_z - 1 are summed: tails at thresholds at or above that floor are exact sums, and
    a threshold below the floor is never chosen (which can only make the result more conservative, never liberal).
    The chosen threshold is the lowest whose bound, multiplied by (1 + FP_ALLOWANCE) for floating-point rounding, stays <=
    level. ``size_bound`` is that bound: (in real arithmetic) a supremum bound over the WHOLE null, not a maximum over sampled points. It is
    conservative (the bound exceeds the true size), never liberal."""
    import numpy as np
    hi_end = (1.0 + margin) / 2.0
    if intervals is None:
        intervals = max(CALIBRATION_INTERVALS, math.ceil(20 * n * (hi_end - margin)))
    if not (1 <= n <= CALIBRATION_N_MAX and 0 < margin < 1 and 0 < level < 1 and intervals >= 1):
        raise ValueError(f"calibration needs 1 <= n <= {CALIBRATION_N_MAX}, 0 < margin < 1, 0 < level < 1, intervals >= 1")
    b, c, z = _support(n, margin)
    full_b, full_c, full_z = b, c, z
    floor = NormalDist().inv_cdf(1 - level) - 1.0
    keep = z >= floor
    b, c, z = b[keep], c[keep], z[keep]
    edges = np.linspace(margin, hi_end, intervals + 1)
    logc, k = _support_logc(n, b, c)
    worst = np.zeros(len(z))
    for lo, hi in zip(edges[:-1], edges[1:], strict=True):
        np.maximum(worst, np.cumsum(np.exp(_interval_log_terms(logc, b, c, k, lo, hi, margin))), out=worst)
    last = np.r_[np.nonzero(np.diff(z))[0], len(z) - 1]
    ok = last[worst[last] * (1 + FP_ALLOWANCE) <= level]
    if len(ok) == 0:
        z_crit, bound = math.inf, 0.0
    else:
        kk = int(ok.max())
        z_crit, bound = float(z[kk]), float(worst[kk])
    # The reduction needs the CHOSEN region R = {computed Z >= z_crit} to be an upper set in b and a lower set in c, as
    # membership is actually decided (the same computed Z the verdict uses) - checked exactly, with no tolerance.
    monotone = True
    if math.isfinite(z_crit):
        monotone = _region_monotone(full_b, full_c, full_z, z_crit, n, margin, _z_of)
        if not monotone:
            z_crit, bound = math.inf, 0.0
    return {"schema": CALIBRATION_SCHEMA, "method": METHOD, "n": n, "margin": margin, "level": level,
            "intervals": intervals, "threshold_floor": floor, "nuisance_range": [margin, hi_end], "b_monotone": monotone,
            "z_critical": z_crit, "size_bound": bound, "normal_z": NormalDist().inv_cdf(1 - level),
            "guarantee": "sup over the composite null of P(Z >= z_critical) <= size_bound <= level (floating point "
                         "within the FP_ALLOWANCE relative factor, not machine-certified); reduction to the boundary "
                         "requires b_monotone", "fp_allowance": FP_ALLOWANCE}


def calibrated_power(n: int, p12: float, p21: float, margin: float, z_critical: float) -> float:
    """P(Z >= z_critical) under the assumed truth (p12, p21): power for the CALIBRATED rule, exact."""
    import numpy as np
    if not 1 <= n <= CALIBRATION_N_MAX:
        raise ValueError(f"n must be in [1, {CALIBRATION_N_MAX}]")
    b, c, z = _support(n, margin)
    sel = z >= z_critical
    return float(np.exp(_log_pmf(n, b[sel], c[sel], p12, p21)).sum())


def p95(values: list[float]) -> float:
    s = sorted(values)
    return s[max(0, math.ceil(0.95 * len(s)) - 1)]


# ── the evidence ────────────────────────────────────────────────────────────────────────────────────────

def _population(corpus_path: Path, spec: VerdictSpec, problems: list[str]) -> dict[str, dict[str, Any]]:
    raw = corpus_path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != spec.identity["corpus_sha256"]:
        problems.append("corpus sha256 differs from the frozen identity")
    pop: dict[str, dict[str, Any]] = {}
    for line in raw.decode("utf-8").splitlines():
        if not line.strip():
            continue
        c = json.loads(line)
        if c.get("split") != "held_out":
            continue
        kind = (c.get("grader") or {}).get("kind")
        pop[c["id"]] = {"stratum": c.get("stratum"), "grader": kind, "measures_quality": kind in REFERENCE_GRADERS}
    counts = Counter(v["stratum"] for v in pop.values())
    if dict(counts) != spec.population:
        problems.append(f"held-out population {dict(counts)} differs from the declared {spec.population}")
    if any(not v["measures_quality"] for v in pop.values()):
        problems.append("a population case has no reference grader: it cannot measure quality")
    return pop


def load(run_dir: str | Path, spec: VerdictSpec, corpus_path: str | Path) -> dict[str, Any]:
    run = Path(run_dir)
    problems: list[str] = []
    pop = _population(Path(corpus_path), spec, problems)
    arms = set(spec.arms)
    # closure
    try:
        report = json.loads((run / "results.json").read_text())
    except (OSError, ValueError):
        report = None
        problems.append("results.json missing or unreadable: the run has no terminal receipt")
    if isinstance(report, dict):
        if report.get("identity") != spec.identity:
            problems.append("results.json identity differs from the frozen identity")
        if report.get("status") != "COMPLETE" or report.get("stop_reasons"):
            problems.append(f"run not COMPLETE: status {report.get('status')}, stops {report.get('stop_reasons')}")
        planned = len(arms) * len(pop)
        if report.get("planned") != planned or report.get("finished") != planned:
            problems.append(f"planned/finished {report.get('planned')}/{report.get('finished')} != {planned}")
        if (report.get("budget") or {}).get("overruns") != 0:
            problems.append("results.json reports reservation overruns (or none recorded)")
    # journal
    reserves: dict[str, dict[str, Any]] = {}
    settles: dict[str, dict[str, Any]] = {}
    per_pair: dict[tuple[str, str], list[str]] = defaultdict(list)
    results: dict[str, dict[str, dict[str, Any]]] = defaultdict(dict)
    evidence: dict[str, Any] = {}
    policy_records: list[dict[str, Any]] = []
    try:
        lines = (run / "journal.jsonl").read_text().splitlines()
    except OSError:
        lines = []
        problems.append("journal.jsonl missing")
    orders_seen = 0
    isolation_seen = 0
    for i, line in enumerate(lines):
        if not line.strip():
            continue
        try:
            rec = json.loads(line)
        except ValueError:
            problems.append(f"journal line {i + 1} unreadable")
            continue
        t = rec.get("type") if isinstance(rec, dict) else None
        if i == 0:
            if t != "header" or {k: rec.get(k) for k in IDENTITY_KEYS} != spec.identity:
                problems.append("journal header missing or its identity differs from the frozen identity")
            continue
        if t not in JOURNAL_TYPES or t == "header":
            problems.append(f"journal line {i + 1}: unexpected record type {t!r}")
        elif t == "order":
            # campaign 61: the dispatch order record - at most one, before any reservation, with a valid mode, seed and
            # digest, and a pair count equal to the frozen population x arms (a short or padded order is not this run)
            orders_seen += 1
            if orders_seen > 1 or reserves:
                problems.append(f"journal line {i + 1}: the order record must appear once, before any reservation")
            elif (rec.get("mode") not in ("arm_major", "interleaved") or not _int(rec.get("seed"))
                  or not (isinstance(rec.get("sha256"), str) and re.fullmatch(r"[0-9a-f]{64}", rec["sha256"]))
                  or rec.get("pairs") != len(pop) * len(arms)):
                problems.append(f"journal line {i + 1}: order record malformed or not this population")
        elif t == "isolation":
            # A8a (17 Oct 2026): the run's learning namespace, verified before dispatch - exactly one record, before any
            # reservation, naming at most one learning arm of this run and the state it started from
            isolation_seen += 1
            learning = rec.get("learning_arms")
            if isolation_seen > 1 or reserves:
                problems.append(f"journal line {i + 1}: the isolation record must appear once, before any reservation")
            elif (not isinstance(learning, list) or len(learning) > 1 or any(a not in arms for a in learning)
                  or (learning and not (isinstance(rec.get("initial_state_digest"), str)
                                        and re.fullmatch(r"[0-9a-f]{64}", rec["initial_state_digest"])))):
                problems.append(f"journal line {i + 1}: isolation record malformed or not this run's arms")
        elif t == "isolation_check":
            # the learner re-read at an envelope recheck; a lost state already stopped the run (a stop record)
            if isolation_seen == 0:
                problems.append(f"journal line {i + 1}: an isolation check before the isolation record")
        elif t == "reserve":
            att, arm, case = rec.get("attempt"), rec.get("arm"), rec.get("case")
            m = re.fullmatch(r"(.+):(.+):([1-9][0-9]*)", att) if isinstance(att, str) else None
            if att in reserves:
                problems.append(f"attempt {att} reserved twice")
            elif not m or (m.group(1), m.group(2)) != (arm, case):
                problems.append(f"attempt id {att!r} does not name its arm and case")
            elif arm not in arms or case not in pop:
                problems.append(f"attempt {att} is outside the frozen population")
            elif int(m.group(3)) != len(per_pair[(arm, case)]) + 1:
                problems.append(f"attempt {att} is out of sequence")
            elif not (_int(rec.get("micros")) and rec["micros"] > 0 and _int(rec.get("input_tokens"))
                      and rec["input_tokens"] >= 0 and _int(rec.get("output_tokens")) and rec["output_tokens"] >= 0):
                problems.append(f"attempt {att}: reservation amounts are not valid integers")
            else:
                reserves[att] = rec
                per_pair[(arm, case)].append(att)
        elif t == "settle":
            att = rec.get("attempt")
            actual, unk = rec.get("actual"), rec.get("unknown")
            if att not in reserves:
                problems.append(f"settle without a prior reserve: {att!r}")
            elif att in settles:
                problems.append(f"attempt {att} settled twice")
            elif not ((actual is None or (_int(actual) and actual >= 0)) and _int(unk) and unk >= 0):
                problems.append(f"attempt {att}: settlement amounts are not valid non-negative integers")
            elif (actual or 0) + unk > reserves[att]["micros"]:
                problems.append(f"attempt {att}: settlement exceeds its reservation (overrun)")
            else:
                settles[att] = rec
        elif t == "case_result":
            arm, case = rec.get("arm"), rec.get("case")
            if arm not in arms or case not in pop:
                problems.append(f"case_result outside the frozen population: {arm}/{case}")
            elif case in results[arm]:
                problems.append(f"duplicate case_result for {arm}/{case}")
            else:
                results[arm][case] = rec
        elif t == "attempt_evidence":
            att = rec.get("attempt")
            if att not in reserves or att in evidence:
                problems.append(f"attempt_evidence for an unknown or repeated attempt: {att!r}")
            else:
                evidence[att] = rec.get("rows")
        elif t == "quality_policy":
            policy_records.append(rec)
        elif t in ("stop", "envelope_changed"):
            problems.append(f"journal records {t}: {rec.get('reason', '')}")
        elif t == "feedback" and rec.get("rating") is not None:
            problems.append(f"held-out feedback was sent for {rec.get('arm')}/{rec.get('case')}")
    if isolation_seen == 0 and lines:
        problems.append("journal has no isolation record: the run's learning namespace was never verified (A8a)")
    # The cost contract (review 38): a cost of zero, or a null actual, is accepted only where the attempt's own record
    # proves it - never read as free inference.
    for att, st in settles.items():
        sent, status, actual, unk, cls = st.get("sent"), st.get("status"), st.get("actual"), st["unknown"], st.get("class")
        why = None
        if sent is False:
            if (actual, unk) != (0, 0):
                why = "not sent, yet charged"
        elif sent is None:
            if not (cls == "interrupted" and actual is None and unk == reserves[att]["micros"]):
                why = "no send state: only an interrupted attempt keeping its whole reservation may omit it"
        elif sent is not True:
            why = "sent must be true, false or null"
        elif status in DOOR_REFUSALS and (actual, unk) == (0, 0):
            pass                                       # a door refusal the spec declared zero-exposure
        elif att not in evidence:
            why = "a sent attempt without its attempt evidence"
        elif actual is None and unk == 0:
            rows = evidence[att]
            if cls == "ok" or not (isinstance(rows, list) and rows and all(r[2] == "NOT_SENT" for r in rows)):
                why = "null cost with no exposure, but the recorded attempts do not show that nothing was dispatched"
        elif cls == "ok" and actual is None and unk <= 0:
            why = "a served answer with neither a known cost nor reserved exposure"
        if why:
            problems.append(f"attempt {att}: {why} (actual {actual}, unknown {unk}, sent {sent}, status {status})")
    if isinstance(report, dict):
        budget = report.get("budget") or {}
        try:
            settled_ok = Decimal(str(budget.get("settled_usd"))) * 1_000_000 == sum((s["actual"] or 0) for s in settles.values())
            unknown_ok = Decimal(str(budget.get("unknown_exposure_usd"))) * 1_000_000 == sum(s["unknown"] for s in settles.values())
            outstanding_ok = Decimal(str(budget.get("outstanding_usd"))) == 0
        except (ArithmeticError, ValueError):
            settled_ok = unknown_ok = outstanding_ok = False
        if not (settled_ok and unknown_ok and outstanding_ok):
            problems.append("results.json budget totals do not reconcile with the journal's settlements "
                            f"(settled {budget.get('settled_usd')}, unknown {budget.get('unknown_exposure_usd')}, "
                            f"outstanding {budget.get('outstanding_usd')})")
    unresolved = [a for a in reserves if a not in settles]
    if unresolved:
        problems.append(f"{len(unresolved)} reservation(s) never settled: unresolved exposure, not zero cost")
    for arm in spec.arms:
        got = results.get(arm, {})
        if set(got) != set(pop):
            problems.append(f"arm {arm}: {len(set(pop) - set(got))} population case(s) missing a result")
        for case, r in got.items():
            exp = pop[case]
            if (r.get("split"), r.get("stratum"), r.get("grader"), r.get("measures_quality")) != \
                    ("held_out", exp["stratum"], exp["grader"], exp["measures_quality"]):
                problems.append(f"{arm}/{case}: result metadata differs from the frozen corpus")
            if r.get("attempts") != len(per_pair[(arm, case)]):
                problems.append(f"{arm}/{case}: attempts {r.get('attempts')} != {len(per_pair[(arm, case)])} reserves")
            cls = r.get("class")
            if not isinstance(cls, str) or (cls == "ok" and not isinstance(r.get("graded_pass"), bool)) \
                    or (cls != "ok" and r.get("graded_pass") is not None):
                problems.append(f"{arm}/{case}: class and graded_pass contradict each other")
            if not (_finite(r.get("latency_ms")) and r["latency_ms"] >= 0):
                problems.append(f"{arm}/{case}: latency_ms missing or not a finite non-negative number")
    # E-1 (review 38): the promoted policy document the quality arms were served under, read by the runner before the
    # first dispatch. Membership is checked against IT, not against the textual disclosure alone.
    profiles: dict[str, dict[str, Any]] = {}
    if spec.quality_arms:
        try:
            raw = (run / "quality-policy.json").read_bytes()
            doc = json.loads(raw)
            if len(policy_records) != 1 or policy_records[0].get("version") != spec.quality_policy_version \
                    or policy_records[0].get("sha256") != hashlib.sha256(raw).hexdigest():
                problems.append("quality-policy.json is not the journalled promoted policy at the frozen version")
            profiles = {p["id"]: p for p in doc.get("profiles", []) if isinstance(p, dict) and "id" in p}
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            problems.append("quality-policy.json missing or unreadable: membership cannot be checked")
    routes: dict[str, Counter[str]] = {}
    for arm in spec.quality_arms:
        c: Counter[str] = Counter()
        for case, r in results.get(arm, {}).items():
            if r.get("class") != "ok":
                continue
            m = re.fullmatch(r"(qualified|baseline|outside); profile=([^;]+); policy=(\d+)(?:; reason=([a-z_]+))?",
                             str(r.get("quality_route") or ""))
            if not m:
                problems.append(f"{arm}/{case}: served without a quality-route receipt ({r.get('quality_route')!r})")
                continue
            if int(m.group(3)) != spec.quality_policy_version:
                problems.append(f"{arm}/{case}: served under policy {m.group(3)}, not the frozen "
                                f"{spec.quality_policy_version}")
            prof = profiles.get(m.group(2))
            if profiles and prof is None:
                problems.append(f"{arm}/{case}: profile {m.group(2)!r} is not in the promoted policy")
            elif prof is not None:
                served = r.get("served_model")
                qualified = {q.get("model") for q in prof.get("qualified") or [] if isinstance(q, dict)}
                chain = {prof.get("baseline"), *(prof.get("baseline_fallbacks") or [])}
                if (m.group(1) == "qualified" and served not in qualified) or \
                        (m.group(1) == "baseline" and served not in chain):
                    c["ineligible"] += 1        # disclosed one state, served a model outside it: a boundary breach
                    continue
            c[m.group(1) + (":" + m.group(4) if m.group(4) else "")] += 1
        routes[arm] = c
    cost: dict[tuple[str, str], int] = defaultdict(int)
    actual_only: dict[tuple[str, str], int] = defaultdict(int)
    unknown: dict[str, int] = defaultdict(int)
    for att, s in settles.items():
        key = (reserves[att]["arm"], reserves[att]["case"])
        cost[key] += (s["actual"] or 0) + s["unknown"]
        actual_only[key] += s["actual"] or 0
        unknown[key[0]] += s["unknown"]
    return {"population": pop, "results": results, "cost": cost, "actual": actual_only, "unknown": unknown,
            "problems": problems, "routes": routes}


def _passes(r: dict[str, Any]) -> int:
    return 1 if r.get("class") == "ok" and r.get("graded_pass") is True else 0


def qualify(run_dir: str | Path, spec: VerdictSpec, corpus_path: str | Path) -> dict[str, Any]:
    data = load(run_dir, spec, corpus_path)
    pop, res, cost, actual = data["population"], data["results"], data["cost"], data["actual"]
    level = spec.alpha / spec.family_size
    zc = NormalDist().inv_cdf(1 - level)
    out: dict[str, Any] = {"schema": "pointsman.live-qualification/v2", "method": METHOD, "regime": spec.regime,
                           "baseline_arm": spec.baseline_arm, "evidence_problems": data["problems"],
                           "family": {"size": spec.family_size, "alpha": spec.alpha, "one_sided_level": level,
                                      "normal_z_reference_only": round(zc, 6)},
                           "baseline_unknown_exposure_micros": data["unknown"].get(spec.baseline_arm, 0), "arms": {}}
    if data["problems"]:
        for arm in spec.candidate_arms:
            out["arms"][arm] = {"verdict": "INCOMPLETE", "incomplete": ["evidence contract breached"], "failed": [],
                                "checks": {}}
        return out
    zcal: dict[int, float] = {}
    for r in spec.calibration:
        fresh = calibrate(r["n"], r["margin"], r["level"], r["intervals"])
        same = math.isclose(fresh["z_critical"], r["z_critical"], rel_tol=1e-12) if math.isfinite(r["z_critical"]) \
            else not math.isfinite(fresh["z_critical"])
        out.setdefault("calibration", []).append(fresh)
        if not same:
            data["problems"].append(f"calibration receipt for n={r['n']} does not reproduce: frozen {r['z_critical']}, "
                                    f"recomputed {fresh['z_critical']}")
        elif not fresh["b_monotone"]:
            data["problems"].append(f"calibration for n={r['n']}: Z is not monotone in b on the support, so the boundary "
                                    "reduction behind the size bound does not hold: no formal qualification")
        zcal[r["n"]] = fresh["z_critical"]
    if data["problems"]:
        out["evidence_problems"] = data["problems"]
        for arm in spec.candidate_arms:
            out["arms"][arm] = {"verdict": "INCOMPLETE", "incomplete": ["calibration not reproduced"], "failed": [],
                                "checks": {}}
        return out
    base = res[spec.baseline_arm]
    cases = sorted(pop)
    for arm in spec.candidate_arms:
        a = res[arm]
        fails: list[str] = []
        checks: dict[str, Any] = {}
        q: dict[str, Any] = {}
        for st in sorted(spec.population):
            sc = [c for c in cases if pop[c]["stratum"] == st]
            b = sum(1 for c in sc if _passes(a[c]) and not _passes(base[c]))
            cnt = sum(1 for c in sc if not _passes(a[c]) and _passes(base[c]))
            n = len(sc)
            import numpy as np
            z = float(_z_of(np.array([float(b)]), np.array([float(cnt)]), n, spec.quality_margin)[0])
            d = (b - cnt) / n
            zc_n = zcal[n]
            ok = z >= zc_n
            q[st] = {"n": n, "arm_rate": round(sum(_passes(a[c]) for c in sc) / n, 6),
                     "baseline_rate": round(sum(_passes(base[c]) for c in sc) / n, 6), "diff": round(d, 6),
                     "arm_only_pass": b, "baseline_only_pass": cnt, "tango_z": round(z, 6),
                     "z_critical_bounded": zc_n, "pass": ok}
            if not ok:
                label = "observed_degradation" if d < -spec.quality_margin else "insufficient_evidence"
                fails.append(f"quality {st}: Tango Z {z:.3f} < bounded critical {zc_n:.3f} ({label})")
        checks["quality"] = q
        if spec.accuracy_floor is not None:
            k_all = sum(1 for c in cases if _passes(a[c]))
            lower = cp_lower_one_sided(k_all, len(cases), spec.alpha)
            ok = lower >= spec.accuracy_floor
            checks["accuracy_floor"] = {"passes": k_all, "n": len(cases), "rate": round(k_all / len(cases), 6),
                                        "cp_lower_one_sided": round(lower, 6), "level": 1 - spec.alpha,
                                        "floor": spec.accuracy_floor, "pass": ok}
            if not ok:
                fails.append(f"accuracy floor: one-sided {1 - spec.alpha:.2f} lower bound {lower:.4f} < floor "
                             f"{spec.accuracy_floor:.4f} ({k_all}/{len(cases)})")
        cb = sum(actual[(spec.baseline_arm, c)] for c in cases) / len(cases)
        ca = sum(cost[(arm, c)] for c in cases) / len(cases)
        if cb <= 0:
            out["arms"][arm] = {"verdict": "INCOMPLETE", "incomplete": ["baseline settled cost is zero: no ratio"],
                                "failed": fails, "checks": checks}
            continue
        ratio = ca / cb
        rng = random.Random(spec.bootstrap_seed)
        boots = []
        for _ in range(spec.bootstrap_samples):
            s = [cases[rng.randrange(len(cases))] for _ in cases]
            sb = sum(actual[(spec.baseline_arm, c)] for c in s)
            boots.append(sum(cost[(arm, c)] for c in s) / sb if sb > 0 else math.inf)
        boots.sort()
        upper = boots[min(len(boots) - 1, math.ceil(0.95 * len(boots)) - 1)]
        ok = ratio <= spec.cost_ratio_max and upper <= spec.cost_ratio_upper_max
        checks["cost"] = {"arm_all_in_mean_micros": round(ca, 3), "baseline_settled_mean_micros": round(cb, 3),
                          "conservative_ratio": round(ratio, 6), "bootstrap_upper": round(upper, 6), "pass": ok}
        if not ok:
            fails.append(f"cost ratio {ratio:.3f} (upper {upper:.3f})")
        la = [float(a[c]["latency_ms"]) if a[c]["class"] == "ok" else math.inf for c in cases]
        lb = [float(base[c]["latency_ms"]) if base[c]["class"] == "ok" else math.inf for c in cases]
        pa, pb = p95(la), p95(lb)
        lat_ratio = pa / pb if 0 < pb < math.inf else math.inf
        ok = lat_ratio <= spec.latency_p95_ratio_max
        checks["latency"] = {"arm_p95_ms": pa, "baseline_p95_ms": pb,
                             "ratio": lat_ratio if math.isfinite(lat_ratio) else "inf", "pass": ok}
        if not ok:
            fails.append(f"latency p95 ratio {lat_ratio}")
        fa = sum(1 for c in cases if a[c]["class"] != "ok") / len(cases)
        fb = sum(1 for c in cases if base[c]["class"] != "ok") / len(cases)
        ok = fa <= spec.failure_rate_max and fa <= fb + spec.failure_excess_max
        checks["failures"] = {"arm_rate": round(fa, 6), "baseline_rate": round(fb, 6), "pass": ok}
        if not ok:
            fails.append(f"failure rate {fa:.4f} (baseline {fb:.4f})")
        if arm in spec.quality_arms:
            rc = data["routes"][arm]
            checks["quality_routes"] = dict(rc)
            if rc.get("outside") or rc.get("ineligible"):
                fails.append(f"quality boundary breached: {rc.get('outside', 0)} outside, {rc.get('ineligible', 0)} "
                             "served by a model the promoted policy does not allow for the disclosed state")
        ue = data["unknown"].get(arm, 0)
        checks["unknown_exposure_micros"] = ue
        if ue != 0:
            fails.append(f"unknown exposure {ue} micros")
        out["arms"][arm] = {"verdict": "FAIL" if fails else "PASS", "failed": fails, "incomplete": [], "checks": checks}
    return out


def main(argv: list[str] | None = None) -> int:
    import argparse
    ap = argparse.ArgumentParser(description="qualify a live held-out run against a frozen verdict spec (contract v2)")
    ap.add_argument("run_dir")
    ap.add_argument("verdict_spec")
    ap.add_argument("corpus")
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    try:
        spec = parse_spec(json.loads(Path(a.verdict_spec).read_text()))
    except (OSError, ValueError) as e:
        print(f"REFUSED: {e}")
        return 2
    report = qualify(a.run_dir, spec, a.corpus)
    Path(a.out).write_text(json.dumps(report, indent=1, sort_keys=True))
    verdicts = {k: v["verdict"] for k, v in report["arms"].items()}
    print(json.dumps(verdicts))
    if verdicts and all(v == "PASS" for v in verdicts.values()):
        return 0
    return 3 if any(v == "INCOMPLETE" for v in verdicts.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
