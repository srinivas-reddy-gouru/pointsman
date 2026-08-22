// The overhead scenario (Arc D's gate; later the Week 12 launch asset in its
// clean-host form). Constant arrival rate against /v1/chat/completions with a
// ZERO-DELAY stub upstream, so the latency measured is the gateway's own cost:
// auth, identity resolution, guardrails, limits, routing, cache lookup, and -
// once the shadow lands - the double composition whose delta this scenario
// exists to expose. A delta needs something to subtract from; run this with
// HARNESS_LABEL=no-shadow-baseline before the shadow flag ever defaults on.
//
//   k6 run examples/load-test/overhead.js
//     GATEWAY_URL  default http://localhost:8080
//     API_KEY      required - a key issued by scripts/overhead-harness.sh
//     RATE         requests per second, default 50
//     DURATION     measured window, default 300s (plus 30s warmup, discarded)
import http from "k6/http";
import { check } from "k6";
import { Trend } from "k6/metrics";

const measured = new Trend("measured_latency", true);

export const options = {
  scenarios: {
    warmup: {
      executor: "constant-arrival-rate",
      rate: Number(__ENV.RATE || 50),
      timeUnit: "1s",
      duration: "30s",
      preAllocatedVUs: 100,
      maxVUs: 400,
      exec: "hit",
      env: { PHASE: "warmup" },
    },
    measure: {
      executor: "constant-arrival-rate",
      rate: Number(__ENV.RATE || 50),
      timeUnit: "1s",
      duration: __ENV.DURATION || "300s",
      startTime: "30s",
      preAllocatedVUs: 100,
      maxVUs: 400,
      exec: "hit",
      env: { PHASE: "measure" },
    },
  },
  // No thresholds: this harness measures, it does not judge. The judgement is
  // the before/after comparison in the results file.
  summaryTrendStats: ["avg", "med", "p(95)", "p(99)", "max"],
};

const url = `${__ENV.GATEWAY_URL || "http://localhost:8080"}/v1/chat/completions`;
const params = {
  headers: {
    "Content-Type": "application/json",
    Authorization: `Bearer ${__ENV.API_KEY}`,
    // the cache would flatten every number into an L1 hit; vary the prompt
    // per request so each one walks the full path
  },
};

export function hit() {
  const body = JSON.stringify({
    model: "overhead-stub",
    messages: [
      { role: "user", content: `overhead probe ${__VU}-${__ITER}-${Date.now()}` },
    ],
    max_tokens: 5,
  });
  const res = http.post(url, body, params);
  check(res, { "status 200": (r) => r.status === 200 });
  // warmup runs as its own scenario and its samples are DISCARDED - only the
  // measure scenario feeds the trend the results line reports
  if (__ENV.PHASE === "measure") {
    measured.add(res.timings.duration);
  }
}

export function handleSummary(data) {
  const t = data.metrics.measured_latency
    ? data.metrics.measured_latency.values
    : {};
  const httpReqs = data.metrics.http_reqs ? data.metrics.http_reqs.values.count : 0;
  const failed = data.metrics.http_req_failed
    ? data.metrics.http_req_failed.values.rate
    : null;
  const line = {
    requests: httpReqs,
    error_rate: failed,
    latency_ms: {
      med: t.med,
      p95: t["p(95)"],
      p99: t["p(99)"],
      max: t.max,
    },
  };
  return {
    stdout: JSON.stringify(line) + "\n",
    [`${__ENV.SUMMARY_PATH || "overhead-summary.json"}`]: JSON.stringify(data, null, 1),
  };
}
