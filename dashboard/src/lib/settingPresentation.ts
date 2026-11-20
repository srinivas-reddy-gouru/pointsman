import type { ConfigEntry } from "@/lib/control";

// Presentation metadata is deliberately separate from the export allowlist. Giving a
// projected setting a readable name must never grant it write/export support.
export const SETTING_LABELS: Record<string, string> = {
  "pointsman.fallback.allow-tier-down": "Allow a lower fallback tier",
  "pointsman.routing.default-tier": "Default tier group",
  "pointsman.routing.balanced-tier": "Balanced tier group",
  "pointsman.routing.quality-tier": "Quality tier group",
  "pointsman.cache.context-mode": "Conversation context policy",
  "pointsman.cache.temperature-mode": "Generation cache policy",
  "pointsman.cache.verification": "Semantic hit verifier",
  "pointsman.routing.default-strategy": "Default model selection",
  "pointsman.routing.provider-limits": "Provider capacity limits",
  "pointsman.routing.capacity-threshold": "Provider capacity cutoff",
  "pointsman.routing.cooldown-seconds": "Provider recovery delay",
  "pointsman.resolution.unknown-model": "Unrecognized model behavior",
  "pointsman.resolution.on-denied": "Model outside the allowed set",
  "pointsman.resolution.omitted-model": "Request with no model",
  "pointsman.bandit.learn-from-direct": "Learning from direct model requests",
  "pointsman.bandit.policy-service-url": "Adaptive routing service",
  "pointsman.bandit.exploration.floor": "Minimum exploration share",
  "pointsman.routing.strategy-availability": "Available routing strategies",
  "pointsman.routing.default-provider": "Initial registry provider",
  "pointsman.routing.rules": "Initial registry patterns",
  "pointsman.jev.enabled": "Classify requests with Jev",
  "pointsman.jev.model": "Jev classifier model",
  "pointsman.jev.question-version": "Classification question version",
  "pointsman.jev.ranking-version": "Task ranking version",
  "pointsman.jev.task-models": "Preferred models by task",
  "pointsman.jev.allowed-tenant-count": "Organizations opted into Jev",
  "pointsman.guardrails.allow-request-override": "Allow requests to skip guardrails",
  "pointsman.guardrails.audit-sample-rate": "Guardrail audit coverage",
  "pointsman.ratelimit.strategy": "Rate-limit method",
  "pointsman.ratelimit.rpm-window-millis": "Configured request counting window",
  "pointsman.ratelimit.tpm-window-millis": "Configured token counting window",
  "pointsman.ratelimit.budget-window-millis": "Configured spending reset window",
  "pointsman.ratelimit.global-rpm": "Gateway-wide request ceiling",
  "pointsman.ratelimit.global-tpm": "Gateway-wide token ceiling",
  "pointsman.ratelimit.global-budget-micros": "Gateway-wide spending ceiling",
  "pointsman.ratelimit.global-concurrency": "Gateway-wide concurrency ceiling",
  "pointsman.ratelimit.tpm.default-output-estimate": "Reserved output when no limit is supplied",
  "pointsman.budget.image-estimate-multiplier": "Image cost reservation multiplier",
  "pointsman.budget.enforcement-enabled": "Enforce spending limits",
  "pointsman.cache.model-key": "Separate cached answers by",
  "pointsman.cache.version": "Cache generation",
  "pointsman.cache.l1.max-weight-bytes": "Exact-cache estimated memory ceiling",
  "pointsman.cache.l1.min-entry-weight-bytes": "Minimum estimated entry size",
  "pointsman.cache.l1.entry-overhead-bytes": "Estimated metadata per cache entry",
  "pointsman.cache.model-ttl-hours": "Answer lifetimes by model",
};

export function descriptiveTitle(key: string): string {
  if (SETTING_LABELS[key]) return SETTING_LABELS[key];
  if (key.startsWith("pointsman.routing.groups.")) return `Routing group: ${key.slice("pointsman.routing.groups.".length)}`;
  if (key.startsWith("pointsman.guardrails.rules.")) return `Guardrail: ${key.slice("pointsman.guardrails.rules.".length).replaceAll("-", " ")}`;
  // An unknown field still retains its exact identity in Technical details and search.
  return key.split(".").at(-1)!.replaceAll("-", " ");
}

const UNLIMITED = new Set(["pointsman.ratelimit.global-rpm", "pointsman.ratelimit.global-tpm", "pointsman.ratelimit.global-budget-micros", "pointsman.ratelimit.global-concurrency"]);
const FRACTIONS = new Set(["pointsman.routing.capacity-threshold", "pointsman.bandit.exploration.floor", "pointsman.guardrails.audit-sample-rate"]);
const number = (value: number) => value.toLocaleString(undefined, { maximumFractionDigits: 6 });

/** Display conversion only: the stored value, draft input and YAML export never change units. */
export function readableValue(entry: ConfigEntry): string {
  const { key, value } = entry;
  if (value == null) return UNLIMITED.has(key) ? "Uncapped" : "Not set";
  if (typeof value === "boolean") return value ? "On" : "Off";
  if (typeof value === "object") {
    const count = Object.keys(value).length;
    return count === 0 ? "None configured" : `${count} ${Array.isArray(value) ? "items" : "entries"} | inspect technical details`;
  }
  if (typeof value !== "number" || !Number.isFinite(value)) return String(value);
  if (FRACTIONS.has(key)) return `${number(value * 100)}%`;
  if (key === "pointsman.ratelimit.global-budget-micros") return `$${number(value / 1_000_000)} USD`;
  if (key.endsWith("-bytes")) {
    for (const [divisor, unit] of [[1073741824, "GiB"], [1048576, "MiB"], [1024, "KiB"]] as const) {
      if (value >= divisor) return `${number(value / divisor)} ${unit}`;
    }
    return `${number(value)} bytes`;
  }
  if (key.endsWith("-millis")) {
    for (const [divisor, unit] of [[86400000, "day"], [3600000, "hour"], [60000, "minute"], [1000, "second"]] as const) {
      if (value > 0 && value % divisor === 0) return `${number(value / divisor)} ${unit}${value === divisor ? "" : "s"}`;
    }
    return `${number(value)} ms`;
  }
  if (key.endsWith("ttl-minutes")) return `${number(value)} minute${value === 1 ? "" : "s"}`;
  if (key.endsWith("ttl-hours")) return `${number(value)} hour${value === 1 ? "" : "s"}`;
  if (key.endsWith("cooldown-seconds")) return `${number(value)} second${value === 1 ? "" : "s"}`;
  if (key.endsWith("global-rpm")) return `${number(value)} requests / window`;
  if (key.endsWith("global-tpm")) return `${number(value)} tokens / window`;
  return number(value);
}

/** Scope prose only; never changes a value, sentinel or export permission. */
export function gatewayCeilingGuidance(key: string): string | null {
  if (!UNLIMITED.has(key)) return null;
  const shared = "Shared across organizations. Organization/application/user/key limits are additional applicable constraints; their windows and units remain separate.";
  return key.endsWith("global-rpm")
    ? `${shared} Example: a gateway-wide limit of 100 requests per minute is shared by organizations A and B, not 100 each.`
    : shared;
}
