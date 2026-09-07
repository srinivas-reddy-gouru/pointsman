import { useState } from "react";
import { Check, ArrowRight } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { sendCompletion, reconstructFlow, type CompletionResult, type FlowStage } from "@/lib/completions";
import { cn } from "@/lib/utils";

const HUE: Record<FlowStage["hue"], string> = {
  sky: "var(--color-aurora-sky)",
  aqua: "#59D3DD",
  iris: "var(--color-primary)",
  violet: "var(--color-aurora-violet)",
  mint: "var(--color-aurora-mint)",
};

const EXAMPLE_PROMPT = "In one sentence, what does an LLM gateway do?";

/**
 * The "send first request" payoff (ruling C, both entry points): fires a REAL /v1 call with
 * the user's raw key (A3) and reconstructs the flow from real response headers (B1).
 *
 * @param rawKey  the just-created key (wizard climax) — held in state, never persisted. When
 *               omitted (the standalone "Test this key" entry), the user pastes their stored
 *               key: we genuinely don't have it (the once-only property in action).
 * @param allowedModels  the key's own grants, or null = no key-level limit - scopes the picker;
 *                       the runtime still intersects org/app/user on top (the hint below the picker says so).
 */
export function SendFirstRequest({
  rawKey,
  allowedModels,
  modelOptions,
  onClose,
}: {
  rawKey?: string;
  allowedModels: string[] | null;
  modelOptions: string[];
  onClose?: () => void;
}) {
  const models = (allowedModels && allowedModels.length > 0 ? allowedModels : modelOptions);
  const [pastedKey, setPastedKey] = useState("");
  const [model, setModel] = useState(models[0] ?? "");
  const [prompt, setPrompt] = useState(EXAMPLE_PROMPT);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<CompletionResult | null>(null);

  const key = rawKey ?? pastedKey.trim();
  const canSend = !!key && !!model && !!prompt.trim() && !busy;

  async function send() {
    setBusy(true);
    setResult(null);
    try {
      setResult(await sendCompletion(key, model, prompt));
    } catch (e) {
      setResult({
        ok: false, status: 0, content: e instanceof Error ? e.message : "Network error",
        errorType: "network_error", headers: {} as never, usage: null, servedModel: null,
      });
    } finally {
      setBusy(false);
    }
  }

  const flow = result ? reconstructFlow(result) : [];

  return (
    <AuroraWash className="rounded-(--radius-card) border border-hairline p-8 sm:p-10">
      <div className="mx-auto max-w-xl">
        <div className="text-center">
          <p className="font-data text-xs uppercase tracking-[0.08em] text-primary-deep">Send your first request</p>
          <h2 className="mt-1 text-2xl font-semibold tracking-tight text-ink">Watch it travel the gateway</h2>
          <p className="mt-1 text-sm text-ink-soft">A real call through your key, routed and traced.</p>
        </div>

        <div className="mt-6 rounded-(--radius-card) border border-white/60 bg-white/70 p-5 shadow-(--shadow-card) backdrop-blur-xl">
          {!rawKey && (
            <div className="mb-4 space-y-1.5">
              <Label htmlFor="sfr-key">Your API key</Label>
              <Input id="sfr-key" className="font-data" value={pastedKey} type="password"
                onChange={(e) => setPastedKey(e.target.value)} placeholder="pointsman_..." />
              <p className="text-xs text-ink-faint">We never stored it - paste the key you saved when you created it.</p>
            </div>
          )}

          <div className="flex items-center gap-3">
            <div className="min-w-0 flex-1">
              <Label htmlFor="sfr-model" className="sr-only">Model</Label>
              <Select value={model} onValueChange={setModel}>
                <SelectTrigger id="sfr-model" className="font-data"><SelectValue placeholder="Pick a model" /></SelectTrigger>
                <SelectContent>
                  {models.map((m) => <SelectItem key={m} value={m} className="font-data">{m}</SelectItem>)}
                </SelectContent>
              </Select>
              {allowedModels && allowedModels.length > 0 && (
                <p className="mt-1 text-[11.5px] text-ink-faint">
                  This list is the key's own grants. The gateway intersects it with the org,
                  app and user levels at request time, so a model listed here can still be
                  refused - the refusal will say which level excluded it.
                </p>
              )}
            </div>
          </div>

          <textarea
            className="mt-3 h-20 w-full rounded-(--radius-control) border border-hairline bg-ground p-3 text-sm text-ink focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
            value={prompt} onChange={(e) => setPrompt(e.target.value)} aria-label="Prompt" />

          <Button className="mt-3 w-full" disabled={!canSend} onClick={send}>
            {busy ? "Sending..." : "Send request"}{!busy && <ArrowRight aria-hidden />}
          </Button>
        </div>

        {result && (
          // a moment surface: the result RISES in (--duration-moment)
          <div className="animate-rise-in mt-5 space-y-4">
            {/* the real response */}
            <div className={cn(
              "rounded-(--radius-card) border p-4",
              result.ok ? "border-hairline bg-ground" : "border-danger/25 bg-danger/5")}>
              <div className="mb-1.5 font-data text-[11px] uppercase tracking-[0.05em] text-ink-faint">
                {result.ok ? `${result.servedModel ?? "response"} | ${result.status}`
                           : `${result.errorType ?? "error"} | ${result.status}`}
              </div>
              <p className={cn("text-sm leading-relaxed", result.ok ? "text-ink" : "text-danger")}>
                {result.content}
              </p>
              {!result.ok && (
                <p className="mt-2 text-xs text-ink-soft">
                  {result.status === 403
                    ? "That's your key's real scope talking - the gateway answered honestly. Adjust the key's allowed models (or pick a different model) and try again."
                    : "A real answer from the gateway - nothing is mocked here. Fix the cause and send again."}
                </p>
              )}
            </div>

            {/* the flow — real header-backed stages only */}
            {flow.length > 0 && (
              <div className="rounded-(--radius-card) border border-hairline bg-ground p-4">
                <div className="mb-3 flex items-center justify-between font-data text-[11px] uppercase tracking-[0.06em] text-ink-faint">
                  <span>Request journey</span>
                  {result.headers.traceId && <span title="trace id">{result.headers.traceId.slice(0, 12)}</span>}
                </div>
                <ol className="space-y-2">
                  {/* causality: the stages land in pipeline order, staggered */}
                  {flow.map((s, i) => (
                    <li key={s.key} className="animate-rise-in flex items-center gap-3"
                      style={{ animationDelay: `${i * 70}ms` }}>
                      <span className="size-2.5 shrink-0 rounded-full" style={{ background: HUE[s.hue] }} aria-hidden />
                      <span className="w-20 shrink-0 text-sm font-medium text-ink">{s.label}</span>
                      <span className="min-w-0 flex-1 truncate font-data text-xs text-ink-soft" title={s.detail}>{s.detail}</span>
                    </li>
                  ))}
                </ol>
                {result.ok && !result.usage && (
                  <p className="mt-2 font-data text-[11px] text-ink-faint">
                    (this provider reported no token usage - no cost to show)
                  </p>
                )}
              </div>
            )}

            {result.ok && (
              // the celebration lands LAST — after the journey finishes staging
              <div style={{ animationDelay: `${flow.length * 70 + 120}ms` }}
                className="animate-rise-in flex items-center justify-center gap-2 rounded-(--radius-card) border border-mint/25 bg-mint/5 p-3 text-sm text-ink">
                <span className="flex size-6 items-center justify-center rounded-full bg-mint/15 text-ok">
                  <Check className="size-4" aria-hidden />
                </span>
                That's your first request through the gateway.
              </div>
            )}
          </div>
        )}

        {onClose && (
          <div className="mt-6 flex justify-center">
            <Button variant="ghost" size="sm" onClick={onClose}>Done</Button>
          </div>
        )}
      </div>
    </AuroraWash>
  );
}
