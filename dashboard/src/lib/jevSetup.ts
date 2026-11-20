import { stringify } from "yaml";
export const JEV_TASKS = [
  "code",
  "summarize",
  "extract",
  "chat",
  "reasoning",
  "knowledge",
] as const;
export const ADVANCED_JEV_LIMITS = ["connect-timeout-ms", "max-concurrent", "requests-per-minute", "max-calls-per-process", "breaker-failures", "breaker-open-ms", "max-input-characters", "max-messages", "max-request-bytes", "max-response-bytes"];
export interface JevDraft {
  model: string;
  endpoint: string;
  tenants: string;
  timeout: string;
  confidence: string;
  rankings: Record<string, string>;
  consent: boolean;
  enabled?: boolean;
  limits?: Record<string, string>;
  probabilityTolerance?: number;
}
export function jevYaml(d: JevDraft, models: string[]): string {
  if (d.enabled !== false && !d.consent)
    throw new Error(
      "Acknowledge the conversation-data export before preparing enabled configuration.",
    );
  let endpoint: URL;
  try {
    endpoint = new URL(d.endpoint);
  } catch {
    throw new Error("Enter a valid HTTPS classifier endpoint.");
  }
  if (
    endpoint.protocol !== "https:" ||
    endpoint.username ||
    endpoint.password ||
    endpoint.search ||
    endpoint.hash
  )
    throw new Error(
      "Classifier endpoint must be HTTPS without credentials, query or fragment.",
    );
  if (!/^jev-\d+\.\d+\.\d+$/.test(d.model))
    throw new Error("Pin a Jev model version (jev-x.y.z).");
  const tenants = d.tenants.split(/[\s,]+/).filter(Boolean);
  if ((d.enabled !== false && !tenants.length) || tenants.includes("*"))
    throw new Error(
      "List explicit tenant identifiers; wildcard access is not supported.",
    );
  const timeout = Number(d.timeout),
    confidence = Number(d.confidence);
  if (
    !d.timeout.trim() ||
    !Number.isSafeInteger(timeout) ||
    timeout < Number(d.limits?.["connect-timeout-ms"] ?? 250) ||
    timeout > 2147483647
  )
    throw new Error(
      "Timeout must be an integer of at least 250 ms (the connection timeout).",
    );
  if (
    !d.confidence.trim() ||
    !Number.isFinite(confidence) ||
    confidence < 0 ||
    confidence > 1
  )
    throw new Error("Confidence must be between 0 and 1.");
  const rankings: Record<string, string[]> = {};
  for (const [task, raw] of Object.entries(d.rankings)) {
    if (!JEV_TASKS.includes(task as (typeof JEV_TASKS)[number]))
      throw new Error("Unknown task label.");
    const ranked = raw
      .split(",")
      .map((v) => v.trim())
      .filter(Boolean);
    if (ranked.length) {
      if (
        ranked.length>1000 ||
        new Set(ranked).size !== ranked.length ||
        ranked.some((m) => !models.includes(m))
      )
        throw new Error(`Use unique registered model IDs for ${task}.`);
      rankings[task] = ranked;
    }
  }
  if (d.enabled !== false && !Object.keys(rankings).length)
    throw new Error("Provide at least one task ranking.");
  for(const [key,value] of Object.entries(d.limits ?? {})) {
    if(!ADVANCED_JEV_LIMITS.includes(key) || !value.trim() || !Number.isSafeInteger(Number(value)) || Number(value)<1 || Number(value)>(key==="max-calls-per-process"?Number.MAX_SAFE_INTEGER:2147483647)) throw new Error(`Invalid positive integer limit: ${key}`);
  }
  return (
    "# LOCAL DRAFT - NOT APPLIED. Merge, validate, restart, then test.\n# Set JEV_API_KEY in your secret manager; no secret is included here.\n# Limits below are explicit per-process starter values, not measured capacity.\n" +
    stringify({
      pointsman: {
        jev: {
          enabled: d.enabled ?? true,
          endpoint: d.endpoint,
          model: d.model,
          "api-key": "${JEV_API_KEY}",
          "allowed-tenants": [...new Set(tenants)],
          "task-models": rankings,
          "timeout-ms": timeout,
          "connect-timeout-ms": Number(d.limits?.["connect-timeout-ms"] ?? 250),
          "minimum-confidence": confidence,
          "max-concurrent": Number(d.limits?.["max-concurrent"] ?? 4),
          "requests-per-minute": Number(d.limits?.["requests-per-minute"] ?? 600),
          "max-calls-per-process": Number(d.limits?.["max-calls-per-process"] ?? 10000),
          "breaker-failures": Number(d.limits?.["breaker-failures"] ?? 5),
          "breaker-open-ms": Number(d.limits?.["breaker-open-ms"] ?? 10000),
          "max-input-characters": Number(d.limits?.["max-input-characters"] ?? 8000),
          "max-messages": Number(d.limits?.["max-messages"] ?? 32),
          "max-request-bytes": Number(d.limits?.["max-request-bytes"] ?? 16384),
          "max-response-bytes": Number(d.limits?.["max-response-bytes"] ?? 16384),
          "probability-tolerance": d.probabilityTolerance ?? 0.000001,
        },
      },
    })
  );
}
export interface JevEvaluation {
  schema: "pointsman-jev-evaluation/v1";
  source: string;
  rows: {
    id: string;
    expected: string;
    predicted: string | null;
    classifier_latency_ms: number;
    classifier_cost_usd: number | null;
    error: string | null;
  }[];
}
export function evaluateJev(text: string) {
  if (text.length > 1_000_000) throw new Error("Evaluation exceeds 1 MB.");
  const data = JSON.parse(text) as JevEvaluation;
  if (
    data?.schema !== "pointsman-jev-evaluation/v1" ||
    typeof data.source !== "string" ||
    !data.source.trim() ||
    !Array.isArray(data.rows) ||
    !data.rows.length ||
    data.rows.length > 10000
  )
    throw new Error("Invalid evaluation artifact.");
  const ids = new Set<string>(),
    labels = [...JEV_TASKS, "unknown"] as string[];
  for (const r of data.rows) {
    if (
      !r ||
      typeof r.id !== "string" ||
      !r.id.trim() ||
      ids.has(r.id) ||
      !labels.includes(r.expected) ||
      (r.predicted !== null && !labels.includes(r.predicted)) ||
      typeof r.classifier_latency_ms !== "number" ||
      !Number.isFinite(r.classifier_latency_ms) ||
      r.classifier_latency_ms < 0 ||
      (r.classifier_cost_usd !== null &&
        (typeof r.classifier_cost_usd !== "number" ||
          !Number.isFinite(r.classifier_cost_usd) ||
          r.classifier_cost_usd < 0)) ||
      (r.error !== null && (typeof r.error !== "string" || !r.error.trim())) ||
      (r.error !== null && r.predicted !== null)
    )
      throw new Error("Invalid or duplicate evaluation row.");
    ids.add(r.id);
  }
  const classified = data.rows.filter(
    (r) => r.predicted !== null && r.error === null,
  );
  const latencies = data.rows
    .map((r) => r.classifier_latency_ms)
    .sort((a, b) => a - b);
  return {
    source: data.source,
    total: data.rows.length,
    classified: classified.length,
    correct: classified.filter((r) => r.expected === r.predicted).length,
    errors: data.rows.filter((r) => r.error !== null).length,
    p95: latencies[Math.ceil(latencies.length * 0.95) - 1],
    cost: data.rows.every((r) => r.classifier_cost_usd !== null)
      ? data.rows.reduce((s, r) => s + r.classifier_cost_usd!, 0)
      : null,
    perTask: labels.map((task) => ({
      task,
      total: data.rows.filter((r) => r.expected === task).length,
      correct: data.rows.filter(
        (r) => r.expected === task && r.predicted === task && r.error === null,
      ).length,
    })),
  };
}
