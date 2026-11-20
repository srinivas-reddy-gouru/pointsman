// The overhead scenario: what the gateway itself costs on /v1/chat/completions,
// against a ZERO-DELAY stub upstream, so the percentiles move with the gateway's
// own work - auth, identity resolution, guardrails, limits, routing, cache.
//
//   k6 run examples/load-test/overhead.js
//     GATEWAY_URL  default http://localhost:8080
//     API_KEY      required - a key issued by scripts/overhead-harness.sh
//     RATE         requests per second, default 50
//     DURATION     measured window PER LEG, default 300s (plus 30s warmup, discarded)
//     HIT_SET      distinct prompts in the cache-hit corpus, default 20
//     STUB_URL     the zero-delay upstream, default http://localhost:8089/overhead
//
// ---------------------------------------------------------------------------
// FOUR LEGS: a baseline, and three questions one number cannot answer.
//
//   direct    The harness calls the zero-delay stub with no gateway in the way.
//             THE FLOOR, and the thing the other three are subtracted from.
//             Without it this harness reported latency and called it overhead;
//             there was nothing to subtract, so the published-sounding number
//             included loopback, the stub, and k6's own client cost.
//
//   no-cache  X-Cache-Control: no-cache. The whole cache block is skipped before
//             the span opens, so this is the apples-to-apples figure: the one
//             comparable to what every other gateway publishes, none of which
//             has an embedding anywhere in its measured path.
//   miss      Cache active, every prompt unseen. The honest full-pipeline
//             number, with the embedding visible in it. Slower than the figure
//             above, and it should be - it is doing more.
//   hit       A small fixed corpus, pre-populated. The payoff leg: one hit
//             replaces a provider round trip.
//
// Overhead is the PERCENTILE-WISE delta of the distributions - overhead p99 :=
// gateway p99 minus direct p99 - never an average of percentiles. Both the raw
// distributions and the deltas are emitted so the subtraction is checkable.
// The miss and no-cache legs pay one local hop to the stub that the direct leg
// makes itself, so that hop cancels; a real deployment pays it to its provider.
//
// ---------------------------------------------------------------------------
// WHY THE PROMPTS LOOK LIKE THIS, and what they used to look like.
//
// This harness previously sent `overhead probe ${VU}-${ITER}-${Date.now()}` with
// a comment claiming that varying the digits made each request walk the full
// path. It did not. Three things stack up:
//
//   - a null temperature counts as deterministic, so the request is cacheable;
//   - the string clears the 20-character minimum-length gate;
//   - and prompts that differ only in digits embed almost identically.
//
// Measured against a live gateway, consecutive probes of that shape matched at
// cosine 0.9939 to 0.9942 against a 0.92 threshold. Four of eight hand-sent
// probes came back X-Cache: HIT-L2. At 50 rps the corpus saturates in seconds
// and essentially the whole run is served from L2, never reaching a provider -
// so the "full path" number was a cache-hit number wearing its name.
//
// Random tokens from a large vocabulary are distinct in EMBEDDING space, not
// just as strings, which is the property that actually matters. Verified: the
// same probe loop with these prompts returns X-Cache: MISS every time.
//
// ---------------------------------------------------------------------------
// AND THE GUARD THAT WOULD HAVE CAUGHT IT.
//
// The Java harness in load-test/ records the X-Cache composition of every leg
// and fails the run if the hit leg is not at least 95% hits. It has never
// published a contaminated number. This harness recorded nothing but the status
// code, so its contamination was invisible for as long as it existed. Each leg
// now asserts its own cache composition as a threshold, and those thresholds
// are SANITY GATES, not performance judgements: they fail a run that measured
// the wrong thing. They say nothing about whether the latency is good, which
// remains the reader's comparison to make between labelled runs.
import http from "k6/http";
import { check } from "k6";
import { Trend, Rate } from "k6/metrics";

const RATE = Number(__ENV.RATE || 50);
const DUR = __ENV.DURATION || "300s";
const HIT_SET = Number(__ENV.HIT_SET || 20);

const directLatency = new Trend("direct_latency", true);
const nocacheLatency = new Trend("nocache_latency", true);
const missLatency = new Trend("miss_latency", true);
const hitLatency = new Trend("hit_latency", true);

// The sanity gates. Each leg must actually be the leg it claims to be.
const nocacheBypassed = new Rate("nocache_was_bypassed");
const missMissed = new Rate("miss_was_miss");
const hitHit = new Rate("hit_was_hit");
// Reported, not gated: an L2 hit still pays an embedding, an L1 hit does not,
// so the hit figure means different things depending on the split. The miss
// leg floods L1 before this leg runs, so expect L2 to dominate.
const hitWasL1 = new Rate("hit_was_l1");

function leg(name, startTime, fn) {
  return {
    executor: "constant-arrival-rate",
    rate: RATE,
    timeUnit: "1s",
    duration: DUR,
    startTime: startTime,
    preAllocatedVUs: 100,
    maxVUs: 400,
    exec: fn,
  };
}

const WARMUP = "30s";
const D = parseInt(DUR, 10);

export const options = {
  scenarios: {
    warmup: {
      executor: "constant-arrival-rate",
      rate: RATE,
      timeUnit: "1s",
      duration: WARMUP,
      preAllocatedVUs: 100,
      maxVUs: 400,
      exec: "warmupHit",
    },
    direct: leg("direct", "30s", "directHit"),
    nocache: leg("nocache", `${30 + D}s`, "nocacheHit"),
    miss: leg("miss", `${30 + 2 * D}s`, "missHit"),
    hit: leg("hit", `${30 + 3 * D}s`, "hitHitFn"),
  },
  thresholds: {
    // Sanity, not judgement - see the header. A run that trips one of these
    // measured something other than what it labelled, and no latency number
    // from it should be published or compared.
    nocache_was_bypassed: ["rate>0.99"],
    miss_was_miss: ["rate>0.99"],
    hit_was_hit: ["rate>0.95"],
    http_req_failed: ["rate<0.001"],
  },
  summaryTrendStats: ["avg", "med", "p(95)", "p(99)", "max"],
};

const url = `${__ENV.GATEWAY_URL || "http://localhost:8080"}/v1/chat/completions`;
const stubUrl = `${__ENV.STUB_URL || "http://localhost:8089/overhead"}/v1/chat/completions`;
const auth = {
  "Content-Type": "application/json",
  Authorization: `Bearer ${__ENV.API_KEY}`,
};

/** Distinct in embedding space, not merely as a string. See the header. */
function uniquePrompt() {
  const w = [];
  for (let i = 0; i < 12; i++) {
    w.push("w" + Math.floor(Math.random() * 50000));
  }
  return "overhead " + w.join(" ");
}

/** The fixed corpus, built once in setup() and shared with every VU. */
export function setup() {
  const prompts = [];
  for (let i = 0; i < HIT_SET; i++) {
    prompts.push(uniquePrompt());
  }
  // Populate, so the hit leg starts against a warm cache rather than spending
  // its first HIT_SET requests missing.
  for (const p of prompts) {
    http.post(url, payload(p), { headers: auth });
  }
  return { prompts: prompts };
}

function payload(prompt) {
  return JSON.stringify({
    model: "overhead-stub",
    messages: [{ role: "user", content: prompt }],
    max_tokens: 5,
  });
}

function cacheOf(res) {
  return (res.headers["X-Cache"] || "(absent)").trim();
}

export function warmupHit() {
  http.post(url, payload(uniquePrompt()), { headers: auth });
  http.post(stubUrl, payload(uniquePrompt()), {
    headers: { "Content-Type": "application/json" },
  });
}

/** No gateway at all. The floor the other three legs subtract. */
export function directHit() {
  const res = http.post(stubUrl, payload(uniquePrompt()), {
    headers: { "Content-Type": "application/json" },
  });
  check(res, { "status 200": (r) => r.status === 200 });
  if (res.status === 200) directLatency.add(res.timings.duration);
}

export function nocacheHit() {
  const res = http.post(url, payload(uniquePrompt()), {
    headers: Object.assign({ "X-Cache-Control": "no-cache" }, auth),
  });
  check(res, { "status 200": (r) => r.status === 200 });
  // "bypassed" is the semantic header's own word for "the block never ran".
  // Asserting MISS alone would pass on a cache that ran and simply did not
  // match, which is the other leg's measurement.
  const bypassed =
    (res.headers["X-Cache-Semantic"] || "").trim() === "bypassed";
  nocacheBypassed.add(bypassed);
  if (bypassed) nocacheLatency.add(res.timings.duration);
}

export function missHit() {
  const res = http.post(url, payload(uniquePrompt()), { headers: auth });
  check(res, { "status 200": (r) => r.status === 200 });
  const missed = cacheOf(res) === "MISS";
  missMissed.add(missed);
  if (missed) missLatency.add(res.timings.duration);
}

export function hitHitFn(data) {
  const p = data.prompts[Math.floor(Math.random() * data.prompts.length)];
  const res = http.post(url, payload(p), { headers: auth });
  check(res, { "status 200": (r) => r.status === 200 });
  const c = cacheOf(res);
  const hit = c === "HIT-L1" || c === "HIT-L2";
  hitHit.add(hit);
  if (hit) {
    hitWasL1.add(c === "HIT-L1");
    hitLatency.add(res.timings.duration);
  }
}

export function handleSummary(data) {
  const v = (name) =>
    data.metrics[name] ? data.metrics[name].values : {};
  const rate = (name) =>
    data.metrics[name] ? data.metrics[name].values.rate : null;
  const round = (x) => (typeof x === "number" ? Math.round(x * 100) / 100 : null);
  const ms = (t) => ({
    med: t.med,
    p95: t["p(95)"],
    p99: t["p(99)"],
    max: t.max,
  });
  const direct = v("direct_latency");
  const delta = (t) => ({
    med: round(t.med - direct.med),
    p95: round(t["p(95)"] - direct["p(95)"]),
    p99: round(t["p(99)"] - direct["p(99)"]),
  });
  const line = {
    requests: data.metrics.http_reqs ? data.metrics.http_reqs.values.count : 0,
    error_rate: data.metrics.http_req_failed
      ? data.metrics.http_req_failed.values.rate
      : null,
    // Raw distributions, so the subtraction below is checkable.
    direct_ms: ms(direct),
    nocache_ms: ms(v("nocache_latency")),
    miss_ms: ms(v("miss_latency")),
    hit_ms: ms(v("hit_latency")),
    // Three numbers, three questions. Quoting one of these without saying which
    // leg it came from is the exact mistake this file was rewritten to stop.
    overhead_ms: {
      nocache: delta(v("nocache_latency")),
      miss: delta(v("miss_latency")),
      hit: delta(v("hit_latency")),
    },
    sanity: {
      nocache_bypassed: rate("nocache_was_bypassed"),
      miss_was_miss: rate("miss_was_miss"),
      hit_was_hit: rate("hit_was_hit"),
      hit_l1_share: rate("hit_was_l1"),
    },
  };
  return {
    stdout: JSON.stringify(line) + "\n",
    [`${__ENV.SUMMARY_PATH || "overhead-summary.json"}`]: JSON.stringify(data, null, 1),
  };
}
