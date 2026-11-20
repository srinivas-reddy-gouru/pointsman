import { useState } from "react";
import { Label } from "@/components/ui/label";
import { Switch } from "@/components/ui/switch";
import { Input } from "@/components/ui/input";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import type { Quirks } from "@/lib/registry";
import { ChevronDown, ChevronRight } from "lucide-react";

/**
 * Ruling B: the quirks field as curated, explained toggles — never raw JSON
 * first. The set is CLOSED server-side (QuirkSet.java refuses unknown
 * keys/values), so the UI enumerates exactly those seven; the "why" copy under
 * each control says what the flag does from the operator's side. A raw-JSON
 * escape hatch sits behind the Advanced disclosure for the long tail.
 */

/** Known-vendor presets, taken verbatim from scripts/onboard-providers.sh. */
export const QUIRK_PRESETS: Record<string, Quirks> = {
  "DeepSeek": { reasoningField: "reasoning_content" },
  "Groq": { streamUsage: "stream_options" },
  "Gemini (OpenAI-compat)": { errorGrammar: "google", maxTokensField: "max_completion_tokens" },
  "xAI Grok": { reasoningTokens: "excluded_from_completion", streamUsage: "stream_options" },
};

function set(quirks: Quirks, key: keyof Quirks, value: Quirks[keyof Quirks] | undefined): Quirks {
  const next = { ...quirks };
  if (value === undefined) {
    delete next[key];
  } else {
    // @ts-expect-error narrow per-key assignment
    next[key] = value;
  }
  return next;
}

function Why({ children }: { children: React.ReactNode }) {
  return <p className="mt-1 text-xs leading-relaxed text-ink-faint">{children}</p>;
}

export function QuirksEditor({
  value,
  onChange,
  showPresets = false,
}: {
  value: Quirks;
  onChange: (quirks: Quirks) => void;
  showPresets?: boolean;
}) {
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const [rawDraft, setRawDraft] = useState<string | null>(null);
  const [rawError, setRawError] = useState<string | null>(null);
  const clamp = value.temperatureClamp;

  return (
    <div className="space-y-5">
      {showPresets && (
        <div>
          <Label>Start from a known vendor</Label>
          <div className="mt-1.5 flex flex-wrap gap-1.5">
            {Object.entries(QUIRK_PRESETS).map(([name, preset]) => (
              <button
                key={name}
                type="button"
                onClick={() => onChange(preset)}
                className="rounded-full border border-hairline bg-surface px-3 py-1 text-xs text-ink-soft hover:border-primary/40 hover:text-ink"
              >
                {name}
              </button>
            ))}
          </div>
          <Why>Presets fill the flags below - the same values the launch onboarding script uses. You can still adjust each one.</Why>
        </div>
      )}

      {/* maxTokensField */}
      <div>
        <Label htmlFor="quirk-max-tokens">Output-limit field</Label>
        <Select
          value={value.maxTokensField ?? "max_tokens"}
          onValueChange={(v) =>
            onChange(set(value, "maxTokensField", v === "max_tokens" ? undefined : (v as Quirks["maxTokensField"])))}
        >
          <SelectTrigger id="quirk-max-tokens" className="mt-1.5">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            <SelectItem value="max_tokens">max_tokens (classic)</SelectItem>
            <SelectItem value="max_completion_tokens">max_completion_tokens (newer)</SelectItem>
          </SelectContent>
        </Select>
        <Why>Where this vendor reads the response-length cap. Newer OpenAI-style APIs renamed it; sending the wrong one gets the cap silently ignored or a 400.</Why>
      </div>

      {/* streamUsage */}
      <div className="flex items-start justify-between gap-4">
        <div>
          <Label htmlFor="quirk-stream-usage">Request token usage on streams</Label>
          <Why>Adds <span className="font-data">stream_options.include_usage</span> so streamed responses report token counts - without it, streaming costs are estimated, not exact.</Why>
        </div>
        <Switch
          id="quirk-stream-usage"
          checked={value.streamUsage === "stream_options"}
          onCheckedChange={(on) => onChange(set(value, "streamUsage", on ? "stream_options" : undefined))}
        />
      </div>

      {/* reasoningField */}
      <div className="flex items-start justify-between gap-4">
        <div>
          <Label htmlFor="quirk-reasoning">Reads R1-style reasoning</Label>
          <Why>Reasoning models (DeepSeek-R1 family) return their thinking in <span className="font-data">reasoning_content</span>; enable so the gateway captures it instead of dropping it.</Why>
        </div>
        <Switch
          id="quirk-reasoning"
          checked={value.reasoningField === "reasoning_content"}
          onCheckedChange={(on) => onChange(set(value, "reasoningField", on ? "reasoning_content" : undefined))}
        />
      </div>

      {/* reasoningTokens */}
      <div className="flex items-start justify-between gap-4">
        <div>
          <Label htmlFor="quirk-reasoning-tokens">Reasoning tokens outside completion_tokens</Label>
          <Why>Some vendors report reasoning tokens only inside <span className="font-data">total_tokens</span>, not <span className="font-data">completion_tokens</span> - without this flag those tokens are invisible to cost, budgets, and routing (measured live: a 41 percent undercount). Leave off for vendors that include them, which is the standard dialect.</Why>
        </div>
        <Switch
          id="quirk-reasoning-tokens"
          checked={value.reasoningTokens === "excluded_from_completion"}
          onCheckedChange={(on) =>
            onChange(set(value, "reasoningTokens", on ? "excluded_from_completion" : undefined))}
        />
      </div>

      {/* systemRole */}
      <div>
        <Label htmlFor="quirk-system-role">System-prompt handling</Label>
        <Select
          value={value.systemRole ?? "system"}
          onValueChange={(v) =>
            onChange(set(value, "systemRole", v === "system" ? undefined : (v as Quirks["systemRole"])))}
        >
          <SelectTrigger id="quirk-system-role" className="mt-1.5">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            <SelectItem value="system">system role (standard)</SelectItem>
            <SelectItem value="developer">rename to developer</SelectItem>
            <SelectItem value="prepend_user">fold into first user message</SelectItem>
          </SelectContent>
        </Select>
        <Why>How system prompts travel: some vendors renamed the role to <span className="font-data">developer</span>; some reject system messages entirely (fold them into the first user turn).</Why>
      </div>

      {/* temperatureClamp */}
      <div>
        <div className="flex items-start justify-between gap-4">
          <div>
            <Label htmlFor="quirk-clamp-min">Clamp temperature</Label>
            <Why>Vendors that reject out-of-range temperatures get requests clamped into [min, max] instead of erroring.</Why>
          </div>
          <Switch
            id="quirk-clamp-toggle"
            aria-label="Clamp temperature"
            checked={clamp !== undefined}
            onCheckedChange={(on) =>
              onChange(set(value, "temperatureClamp", on ? [0, 1] : undefined))}
          />
        </div>
        {clamp && (
          <div className="mt-2 flex items-center gap-2">
            <Input
              id="quirk-clamp-min"
              type="number" step="0.1" className="w-24 font-data" value={clamp[0]}
              aria-label="Minimum temperature"
              onChange={(e) => onChange(set(value, "temperatureClamp", [Number(e.target.value), clamp[1]]))}
            />
            <span className="text-ink-faint">to</span>
            <Input
              type="number" step="0.1" className="w-24 font-data" value={clamp[1]}
              aria-label="Maximum temperature"
              onChange={(e) => onChange(set(value, "temperatureClamp", [clamp[0], Number(e.target.value)]))}
            />
          </div>
        )}
      </div>

      {/* errorGrammar */}
      <div>
        <Label htmlFor="quirk-error-grammar">Error dialect</Label>
        <Select
          value={value.errorGrammar ?? "openai"}
          onValueChange={(v) =>
            onChange(set(value, "errorGrammar", v === "openai" ? undefined : (v as Quirks["errorGrammar"])))}
        >
          <SelectTrigger id="quirk-error-grammar" className="mt-1.5">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            <SelectItem value="openai">OpenAI-style errors</SelectItem>
            <SelectItem value="google">Google-style errors</SelectItem>
          </SelectContent>
        </Select>
        <Why>Which error JSON the vendor speaks. Getting this right is how failures classify correctly - retry a rate-limit, don't retry a bad request.</Why>
      </div>

      {/* Advanced: raw JSON escape hatch */}
      <div className="border-t border-hairline pt-3">
        <button
          type="button"
          className="text-xs font-medium text-ink-faint hover:text-ink"
          onClick={() => { setAdvancedOpen(!advancedOpen); setRawDraft(null); setRawError(null); }}
          aria-expanded={advancedOpen}
        >
          {advancedOpen ? <ChevronDown aria-hidden className="inline size-3.5" />
                         : <ChevronRight aria-hidden className="inline size-3.5" />} Advanced - edit raw quirks JSON
        </button>
        {advancedOpen && (
          <div className="mt-2">
            <textarea
              aria-label="Raw quirks JSON"
              className="h-28 w-full rounded-(--radius-control) border border-hairline bg-surface p-3 font-data text-xs text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
              value={rawDraft ?? JSON.stringify(value, null, 2)}
              onChange={(e) => {
                setRawDraft(e.target.value);
                try {
                  onChange(JSON.parse(e.target.value));
                  setRawError(null);
                } catch {
                  setRawError("Not valid JSON yet - the toggles above still hold the last good value.");
                }
              }}
            />
            {rawError && <p role="alert" className="mt-1 text-xs text-danger">{rawError}</p>}
            <Why>The server refuses unknown keys or values (the quirk set is closed) - this hatch is for pasting a known-good config, not inventing new flags.</Why>
          </div>
        )}
      </div>
    </div>
  );
}
