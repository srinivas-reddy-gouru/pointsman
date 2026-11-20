import { descriptiveTitle } from "@/lib/settingPresentation";
import { stringify } from "yaml";
import type { ConfigEntry, EffectiveConfig } from "@/lib/control";

export type ConfigArea = keyof EffectiveConfig;
export const CONFIG_AREAS: { id: ConfigArea; label: string; description: string; path: string }[] = [
  { id: "routing", label: "Routing", description: "Choose a model. Know the fallback.", path: "/control/routing" },
  { id: "guardrails", label: "Guardrails", description: "Decide what gets through.", path: "/control/guardrails" },
  { id: "budgets", label: "Budgets", description: "Keep usage within your limits.", path: "/control/budgets" },
  { id: "cache", label: "Cache", description: "Reuse answers with intention.", path: "/control/cache" },
];

type Guide = { title: string; effect: string; unit?: string; min?: number; max?: number; integer?: boolean };
// Only explicitly reviewed configuration properties are exportable. EffectiveConfig also contains
// projections (counts, strategy availability, DB guardrail rows): those are NOT configuration files.
export const SETTING_GUIDES: Record<string, Guide> = {
  "pointsman.cache.enabled": { title: "Answer reuse", effect: "Turning this off sends cache-eligible requests on to routing. It does not delete stored entries." },
  "pointsman.cache.min-prompt-chars": { title: "Minimum prompt length", unit: "characters", min: 1, integer: true, max: 2147483647, effect: "Shorter prompts bypass caching. A length check is not a token-window check." },
  "pointsman.cache.l1.max-size": { title: "Exact-cache capacity", unit: "entries", min: 1, integer: true, max: 2147483647, effect: "A larger ceiling can retain more answers. The byte-weight ceiling can still evict entries sooner." },
  "pointsman.cache.l1.ttl-minutes": { title: "Exact-answer lifetime", unit: "minutes", min: 1, integer: true, max: 2147483647, effect: "Longer lifetimes improve reuse but can keep outdated answers available longer." },
  "pointsman.cache.l2.ttl-hours": { title: "Semantic-answer lifetime", unit: "hours", min: 1, integer: true, max: 2147483647, effect: "Sets the general lifetime for semantic entries. Per-model overrides can differ." },
  "pointsman.cache.modalities.text.threshold": { title: "Similarity threshold", unit: "cosine score", min: Number.MIN_VALUE, max: 1, effect: "A higher threshold admits fewer semantic matches. Similarity is not a probability of correctness; the verifier still has to accept the pair." },
  "pointsman.cache.refresh-on-hit": { title: "Extend lifetime on reuse", effect: "A hit can extend a cached answer's lifetime. Frequently reused answers may remain longer." },
  "pointsman.fallback.max-attempts": { title: "Provider attempt limit", unit: "attempts", min: 1, integer: true, max: 2147483647, effect: "More allowed attempts can improve recovery but add latency and potentially provider cost. Eligibility and retry rules still apply." },
  "pointsman.fallback.allow-tier-up": { title: "Allow a higher fallback tier", effect: "Allows eligible fallback to a higher tier, which may cost more. It does not override access or budget checks." },
  "pointsman.routing.smart-routing-enabled": { title: "Route blank-model requests", effect: "Enables tier routing for requests without a model. Explicit model and group requests follow their own rules." },
  "pointsman.guardrails.enabled": { title: "Guardrail chain", effect: "Disabling the chain removes its input and output checks. Review this as a security-sensitive change." },
};

export function settingTitle(key: string): string {
  return SETTING_GUIDES[key]?.title ?? descriptiveTitle(key);
}

export function settingValue(value: unknown): string {
  if (value == null) return "Not set";
  if (typeof value === "boolean") return value ? "On" : "Off";
  if (typeof value === "object") return JSON.stringify(value);
  return String(value);
}

export function flattenConfig(config: EffectiveConfig) {
  return CONFIG_AREAS.flatMap(({ id }) => config[id].map((entry) => ({ ...entry, area: id })));
}

export type DraftChange = { before: unknown; raw: string };
export type Drafts = Record<string, DraftChange>;

export function parseDraft(entry: ConfigEntry, raw: string): { value?: boolean | number; error?: string } {
  const guide = SETTING_GUIDES[entry.key];
  if (!guide) return { error: "Use this setting's dedicated editor or operator configuration." };
  if (typeof entry.value === "boolean") {
    return raw === "true" || raw === "false" ? { value: raw === "true" } : { error: "Choose on or off." };
  }
  if (typeof entry.value !== "number") return { error: "This value is not supported by the draft editor." };
  if (!raw.trim()) return { error: "Enter a number. Blank does not mean zero." };
  const value = Number(raw);
  if (!Number.isFinite(value)) return { error: "Enter a finite number." };
  if (guide.integer && !Number.isSafeInteger(value)) return { error: "Enter a whole number within the supported range." };
  if (guide.min !== undefined && value < guide.min) return { error: guide.min === Number.MIN_VALUE ? "Enter a value greater than 0." : `Enter at least ${guide.min}.` };
  if (guide.max !== undefined && value > guide.max) return { error: `Enter no more than ${guide.max}.` };
  return { value };
}

export function reviewDraft(config: EffectiveConfig, drafts: Drafts) {
  const entries = flattenConfig(config);
  return Object.entries(drafts).map(([key, draft]) => {
    const entry = entries.find((e) => e.key === key);
    const parsed = entry ? parseDraft(entry, draft.raw) : { error: "This setting is no longer in the fetched configuration." };
    const conflict = !!entry && JSON.stringify(entry.value) !== JSON.stringify(draft.before);
    return { key, draft, entry, ...parsed, conflict };
  });
}

export function exportDraft(config: EffectiveConfig, drafts: Drafts): string {
  const rows = reviewDraft(config, drafts);
  if (!rows.length || rows.some((r) => r.error || r.conflict)) throw new Error("Resolve invalid or changed settings before exporting.");
  return "# Pointsman configuration draft - NOT APPLIED\n"
    + "# Merge into your operator-managed configuration; this is a partial file.\n"
    + "# Environment variables and deployment overlays can override these values.\n"
    + "# Validate on your gateway version, deploy/refresh as required, then fetch effective settings again.\n"
    + stringify(Object.fromEntries(rows.map((r) => [r.key, r.value])));
}

export function budgetForecast(cap: number, spent: number, daily: number) {
  const remaining = Math.max(0, cap - spent);
  return { remaining, days: daily > 0 ? remaining / daily : null, usedPercent: cap > 0 ? Math.min(100, spent / cap * 100) : spent > 0 ? 100 : 0 };
}
