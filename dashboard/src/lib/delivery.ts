import { stringify } from "yaml";
import {
  SETTING_GUIDES,
  flattenConfig,
  parseDraft,
  reviewDraft,
  type Drafts,
} from "@/lib/configStudio";
import type { EffectiveConfig } from "@/lib/control";
export interface ReleaseChange {
  key: string;
  before: boolean | number;
  after: boolean | number;
  activation: string;
}
export interface ReleasePlan {
  schema: "pointsman-config-review/v1";
  name: string;
  created_at: string;
  changes: ReleaseChange[];
}
export function makeRelease(
  config: EffectiveConfig,
  key: string,
  raw: string,
  name: string,
): ReleasePlan {
  const entry = flattenConfig(config).find((e) => e.key === key);
  if (
    !entry ||
    !Object.hasOwn(SETTING_GUIDES, key) ||
    !["boolean", "number"].includes(typeof entry.value)
  )
    throw new Error("Choose a supported scalar setting with a known baseline.");
  const parsed = parseDraft(entry, raw);
  if (parsed.error || parsed.value === undefined)
    throw new Error(parsed.error ?? "Invalid value");
  if (parsed.value === entry.value)
    throw new Error("There is no change to deliver.");
  if (!name.trim() || name.length > 120)
    throw new Error("Name this change (up to 120 characters).");
  return {
    schema: "pointsman-config-review/v1",
    name: name.trim(),
    created_at: new Date().toISOString(),
    changes: [
      {
        key,
        before: entry.value as boolean | number,
        after: parsed.value,
        activation: entry.mutability,
      },
    ],
  };
}
export function releaseFromDrafts(
  config: EffectiveConfig,
  drafts: Drafts,
): ReleasePlan {
  const rows = reviewDraft(config, drafts);
  if (!rows.length || rows.some((r) => r.error || r.conflict || !r.entry))
    throw new Error(
      "Resolve invalid or stale drafts before preparing delivery.",
    );
  return readRelease(
    JSON.stringify({
      schema: "pointsman-config-review/v1",
      name: "Configuration Studio review",
      created_at: new Date().toISOString(),
      changes: rows.map((r) => ({
        key: r.key,
        before: r.draft.before,
        after: r.value,
        activation: r.entry!.mutability,
      })),
    }),
  );
}
export function readRelease(text: string): ReleasePlan {
  if (text.length > 100_000) throw new Error("Release file exceeds 100 KB.");
  const plan = JSON.parse(text) as ReleasePlan;
  if (
    plan?.schema !== "pointsman-config-review/v1" ||
    typeof plan.name !== "string" ||
    !plan.name.trim() ||
    typeof plan.created_at !== "string" ||
    !Number.isFinite(Date.parse(plan.created_at)) ||
    !Array.isArray(plan.changes) ||
    !plan.changes.length ||
    plan.changes.length > 100
  )
    throw new Error("Invalid release package.");
  const seen = new Set<string>();
  for (const c of plan.changes) {
    if (
      !c ||
      typeof c.key !== "string" ||
      !Object.hasOwn(SETTING_GUIDES, c.key) ||
      seen.has(c.key) ||
      !["boot", "refreshable", "live"].includes(c.activation)
    )
      throw new Error("Unknown, duplicate or unsupported setting.");
    for (const value of [c.before, c.after]) {
      if (
        !["boolean", "number"].includes(typeof value) ||
        (typeof value === "number" && !Number.isFinite(value))
      )
        throw new Error("Invalid scalar value.");
      const checked = parseDraft(
        {
          key: c.key,
          value: c.before,
          mutability: "boot",
          source: "yaml",
          description: "",
        },
        String(value),
      );
      if (checked.error || checked.value !== value)
        throw new Error("Value violates the supported setting contract.");
    }
    // Setting guides are numeric or boolean; enforce the key's kind even when the file lies about its baseline.
    const booleanKey = [
      "pointsman.cache.enabled",
      "pointsman.cache.refresh-on-hit",
      "pointsman.fallback.allow-tier-up",
      "pointsman.routing.smart-routing-enabled",
      "pointsman.guardrails.enabled",
    ].includes(c.key);
    if (
      typeof c.before !== (booleanKey ? "boolean" : "number") ||
      typeof c.after !== typeof c.before
    )
      throw new Error("Setting type mismatch.");
    seen.add(c.key);
  }
  return plan;
}
export function releaseYaml(plan: ReleasePlan, direction: "before" | "after") {
  readRelease(JSON.stringify(plan));
  const root: Record<string, unknown> = {};
  for (const c of plan.changes) {
    const keys = c.key.split(".");
    let node = root;
    for (const key of keys.slice(0, -1)) {
      node[key] ??= {};
      node = node[key] as Record<string, unknown>;
    }
    node[keys.at(-1)!] = c[direction];
  }
  return (
    `# PARTIAL ${direction === "after" ? "DEPLOYMENT" : "ROLLBACK"} VALUES - merge with your managed configuration\n# Effective values can originate in environment overrides; update the authoritative source.\n` +
    stringify(root)
  );
}
export function compareRelease(
  plan: ReleasePlan,
  config: EffectiveConfig,
  direction: "before" | "after",
) {
  return plan.changes.map((c) => {
    const e = flattenConfig(config).find((e) => e.key === c.key);
    return {
      key: c.key,
      expected: c[direction],
      actual: e?.value,
      match: !!e && e.value === c[direction],
    };
  });
}
export function downloadText(
  name: string,
  text: string,
  type = "application/json",
) {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  a.click();
  URL.revokeObjectURL(url);
}
