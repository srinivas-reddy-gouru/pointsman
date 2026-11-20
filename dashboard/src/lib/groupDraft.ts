import { stringify } from "yaml";
import type { GroupReference } from "@/lib/registry";
import { STRATEGY_CATALOG } from "@/pages/control/strategyCatalog";

/** objective: what a bandit group optimises (16 Oct 2026). Ignored, and never exported, for any other strategy. */
export interface GroupDraft { name: string; strategy: string; description: string; when: string; downgradeTo: string; learnedWeights: boolean; sessionAffinity: boolean; candidates: { modelId: string; weight: string }[]; objective?: "balanced" | "cost" }
export function groupDraftErrors(draft: GroupDraft, models: (GroupReference & { aliases?: string[] | null })[], groupNames: string[]): string[] {
  const errors: string[] = [];
  if (!/^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(draft.name)) errors.push("Use 1-64 letters, numbers, hyphens or underscores, starting with a letter.");
  if (groupNames.includes(draft.name) || models.some(m => m.model_id === draft.name || m.aliases?.includes(draft.name))) errors.push("This name already belongs to a group or registered model.");
  if (!STRATEGY_CATALOG.some(s => s.name === draft.strategy)) errors.push("Choose a supported strategy.");
  if (draft.candidates.length > 1000) errors.push("A draft supports at most 1000 members.");
  if (!draft.candidates.length) errors.push("Select at least one enabled model.");
  if (new Set(draft.candidates.map(c => c.modelId)).size !== draft.candidates.length) errors.push("Each model can appear only once.");
  for (const c of draft.candidates) {
    if (!models.some(m => m.id === c.modelId && m.enabled)) errors.push("A selected model is missing or disabled. Refresh and review the selection.");
    if (!/^\d+$/.test(c.weight) || !Number.isSafeInteger(Number(c.weight)) || Number(c.weight) < 1 || Number(c.weight) > 2147483647) errors.push("Weights must be positive whole numbers within the gateway integer range.");
  }
  if (draft.candidates.reduce((sum, c) => sum + Number(c.weight), 0) > 2147483647) errors.push("The total weight exceeds the gateway integer range.");
  if (draft.downgradeTo && (!groupNames.includes(draft.downgradeTo) || draft.downgradeTo === draft.name)) errors.push("Choose an existing, different fallback group.");
  return [...new Set(errors)];
}
export function exportGroupDraft(draft: GroupDraft, models: (GroupReference & { aliases?: string[] | null })[], groupNames: string[]): string {
  const errors = groupDraftErrors(draft, models, groupNames);
  if (errors.length) throw new Error(errors.join(" "));
  const group = {
    strategy: draft.strategy,
    description: draft.description || undefined,
    when: draft.when || undefined,
    "downgrade-to": draft.downgradeTo || undefined,
    "learned-weights": draft.learnedWeights,
    "session-affinity": draft.sessionAffinity,
    // the server refuses an objective on a non-bandit group, and "balanced" is the default: written only when it matters
    objective: draft.strategy === "bandit" && draft.objective === "cost" ? "cost" : undefined,
    candidates: draft.candidates.map(c => { const m = models.find(m => m.id === c.modelId)!; return { provider: m.provider_name, model: m.model_id, weight: Number(c.weight) }; }),
  };
  return "# LOCAL DRAFT - NOT APPLIED\n# Merge this group into your existing configuration; do not replace the file.\n# Validate on your gateway version, restart, and verify the effective group.\n" + stringify({ pointsman: { routing: { groups: { [draft.name]: group } } } });
}
