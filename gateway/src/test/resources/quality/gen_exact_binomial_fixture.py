"""Independent reference values for ExactBinomial (Clopper-Pearson), computed with SciPy - a different implementation
(Boost / cephes via scipy.stats) from the Apache Commons Math code under test. Run with any Python that has SciPy:

    python3 gateway/src/test/resources/quality/gen_exact_binomial_fixture.py

It rewrites exact_binomial_fixture.json beside it. ExactBinomialFixtureTest compares the Java results to it.
"""
import json
import pathlib
import platform

import scipy
from scipy.stats import binomtest

CASES = []
for n in (1, 2, 5, 10, 20, 30, 59, 60, 100, 299, 300, 1000, 5000):
    for x in sorted({0, 1, n // 4, n // 2, (9 * n) // 10, n - 1, n}):
        if 0 <= x <= n:
            for alpha in (0.05, 0.01, 0.05 / 6, 0.05 / 21, 0.001):
                CASES.append((x, n, alpha))

rows = []
for x, n, alpha in CASES:
    ci = binomtest(x, n).proportion_ci(confidence_level=1 - alpha, method="exact")
    rows.append({"successes": x, "trials": n, "alpha": alpha, "lower": float(ci.low), "upper": float(ci.high)})

out = {
    "schema": "exact-binomial-fixture/v1",
    "generator": "scipy.stats.binomtest(...).proportion_ci(method='exact')",
    "scipy": scipy.__version__,
    "python": platform.python_version(),
    "cases": rows,
}
path = pathlib.Path(__file__).with_name("exact_binomial_fixture.json")
path.write_text(json.dumps(out, indent=1) + "\n")
print(path, len(rows))
