import { describe, it, expect } from "vitest";
import { parse } from "yaml";
import {
  makeRelease,
  releaseFromDrafts,
  readRelease,
  releaseYaml,
  compareRelease,
} from "@/lib/delivery";
import { jevYaml, evaluateJev, type JevDraft } from "@/lib/jevSetup";
import { reviewAttestation } from "@/lib/recovery";
import type { EffectiveConfig } from "@/lib/control";
const config: EffectiveConfig = {
  routing: [],
  guardrails: [],
  budgets: [],
  cache: [
    {
      key: "pointsman.cache.enabled",
      value: true,
      source: "yaml",
      mutability: "boot",
      description: "",
    },
  ],
};
const plan = () =>
  makeRelease(config, "pointsman.cache.enabled", "false", "Reduce cache reuse");
describe("file-managed delivery", () => {
  it("carries Studio drafts into delivery and rejects stale baselines", () => {
    const drafts = {
      "pointsman.cache.enabled": { before: true, raw: "false" },
    };
    expect(releaseFromDrafts(config, drafts).changes).toEqual(plan().changes);
    drafts["pointsman.cache.enabled"].before = false;
    expect(() => releaseFromDrafts(config, drafts)).toThrow();
  });
  it("exports independent desired/rollback values and compares fresh evidence", () => {
    const p = readRelease(JSON.stringify(plan()));
    expect(parse(releaseYaml(p, "after"))).toEqual({
      pointsman: { cache: { enabled: false } },
    });
    expect(parse(releaseYaml(p, "before"))).toEqual({
      pointsman: { cache: { enabled: true } },
    });
    expect(compareRelease(p, config, "before")[0].match).toBe(true);
    expect(compareRelease(p, config, "after")[0].match).toBe(false);
    expect(
      compareRelease(p, { ...config, cache: [] }, "after")[0].actual,
    ).toBeUndefined();
  });
  it.each(["constructor", "__proto__", "pointsman.secret.api-key"])(
    "rejects unsupported package key %s",
    (key) => {
      const p = plan();
      p.changes[0].key = key;
      expect(() => readRelease(JSON.stringify(p))).toThrow();
    },
  );
  it("rejects a non-string setting key", () => {
    const p = JSON.parse(JSON.stringify(plan()));
    p.changes[0].key = ["pointsman.cache.enabled"];
    expect(() => readRelease(JSON.stringify(p))).toThrow();
  });
  it("rejects duplicate keys and forged types", () => {
    const p = plan();
    p.changes.push(p.changes[0]);
    expect(() => readRelease(JSON.stringify(p))).toThrow();
    p.changes.pop();
    p.changes[0].before = 1;
    p.changes[0].after = 2;
    expect(() => readRelease(JSON.stringify(p))).toThrow();
  });
  it("rejects absent baseline, no change, malformed and oversized files", () => {
    expect(() => makeRelease(config, "missing", "2", "x")).toThrow();
    expect(() =>
      makeRelease(config, "pointsman.cache.enabled", "true", "x"),
    ).toThrow();
    expect(() => readRelease("{")).toThrow();
    expect(() => readRelease("x".repeat(100001))).toThrow();
  });
});
const jev = (patch: Partial<JevDraft> = {}): JevDraft => ({
  model: "jev-1.13.0",
  endpoint: "https://api.typesafe.ai/v1/systemone",
  tenants: "tenant-a",
  timeout: "750",
  confidence: "0.8",
  rankings: { code: "model-a,model-b" },
  consent: true,
  ...patch,
});
describe("Jev authoring", () => {
  it("pins explicit limits and exports only a secret reference", () => {
    const value = parse(jevYaml(jev(), ["model-a", "model-b"])).pointsman.jev;
    expect(value["api-key"]).toBe("${JEV_API_KEY}");
    expect(value["task-models"].code).toEqual(["model-a", "model-b"]);
    expect(value["max-calls-per-process"]).toBe(10000);
  });
  it.each([
    { consent: false },
    { tenants: "*" },
    { tenants: "" },
    { model: "latest" },
    { endpoint: "http://example.com" },
    { endpoint: "https://user:password@example.com" },
    { endpoint: "https://example.com?token=x" },
    { timeout: "249" },
    { confidence: "NaN" },
    { confidence: "" },
    { rankings: { unknown: "model-a" } },
    { rankings: { code: "missing" } },
    { rankings: { code: "model-a,model-a" } },
  ])("blocks invalid setup %j", (patch) =>
    expect(() =>
      jevYaml(jev(patch as Partial<JevDraft>), ["model-a", "model-b"]),
    ).toThrow(),
  );
});
const evaluation = () => ({
  schema: "pointsman-jev-evaluation/v1",
  source: "run-42 / corpus-3",
  rows: [
    {
      id: "a",
      expected: "code",
      predicted: "code",
      classifier_latency_ms: 10,
      classifier_cost_usd: 0.001,
      error: null,
    },
    {
      id: "b",
      expected: "chat",
      predicted: null,
      classifier_latency_ms: 40,
      classifier_cost_usd: null,
      error: "timeout",
    },
  ],
});
describe("Jev measured-result contracts", () => {
  it("keeps errors in the denominator and missing cost unknown", () => {
    const result = evaluateJev(JSON.stringify(evaluation()));
    expect(result).toMatchObject({
      total: 2,
      classified: 1,
      correct: 1,
      errors: 1,
      p95: 40,
      cost: null,
    });
  });
  it("rejects duplicate rows, invalid labels and contradictory outcomes", () => {
    const e = evaluation();
    e.rows[1].id = "a";
    expect(() => evaluateJev(JSON.stringify(e))).toThrow();
    e.rows[1].id = "b";
    e.rows[0].expected = "invented";
    expect(() => evaluateJev(JSON.stringify(e))).toThrow();
    e.rows[0].expected = "code";
    e.rows[0].error = "failed";
    expect(() => evaluateJev(JSON.stringify(e))).toThrow();
  });
});
const trust = {
  tag: "tenant-a",
  generation: 3,
  state: "FENCED",
  activation: "PENDING",
};
describe("recovery review", () => {
  it("preserves micros, evidence and exact generation", () =>
    expect(
      reviewAttestation(
        trust,
        "incident-1",
        '{"{tenant-a}:limitrule:r1:202609":123}',
      ),
    ).toEqual({
      expected_generation: 3,
      evidence_ref: "incident-1",
      balances: { "{tenant-a}:limitrule:r1:202609": 123 },
    }));
  it.each([
    "{}",
    "[]",
    "null",
    '{"{other}:limitrule:r":1}',
    '{"{tenant-a}:limitrule:r":-1}',
    '{"{tenant-a}:limitrule:r":1.5}',
    '{"{tenant-a}:limitrule:r":9007199254740992}',
    '{"{tenant-a}:limitrule:r":1,"{tenant-a}:limitrule:r":2}',
  ])("refuses unsafe or ambiguous balance input %s", (text) =>
    expect(() => reviewAttestation(trust, "incident", text)).toThrow(),
  );
  it("refuses trusted, imprecise-generation and evidence-free reviews", () => {
    for (const row of [
      { ...trust, state: "TRUSTED" },
      { ...trust, generation: 9007199254740992 },
    ])
      expect(() =>
        reviewAttestation(row, "incident", '{"{tenant-a}:limitrule:r":1}'),
      ).toThrow();
    expect(() =>
      reviewAttestation(trust, " ", '{"{tenant-a}:limitrule:r":1}'),
    ).toThrow();
  });
});
