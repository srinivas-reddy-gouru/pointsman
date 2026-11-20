import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Check, ChevronRight } from "lucide-react";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { ProbeChip } from "@/components/registry/StatusChip";
import { providers, type AdapterType, type Provider } from "@/lib/registry";
import { ApiError } from "@/lib/api";

/**
 * Ruling A: the FIRST provider is a guided moment (<AuroraWash/>), not a form.
 * The onboarding path the backend documents: create (disabled) → probe →
 * enable. Each step animates in; the payoff is a live, enabled provider.
 */
const ADAPTERS: { value: AdapterType; label: string; url: string; cred: string }[] = [
  { value: "openai_compatible", label: "OpenAI-compatible", url: "https://api.deepseek.com", cred: "env:DEEPSEEK_API_KEY" },
  { value: "openai", label: "OpenAI", url: "", cred: "env:OPENAI_API_KEY" },
  { value: "anthropic", label: "Anthropic", url: "", cred: "env:ANTHROPIC_API_KEY" },
  { value: "ollama", label: "Ollama (local)", url: "http://localhost:11434", cred: "" },
];

type Step = "adapter" | "connect" | "probe" | "done";

export function ProviderWizard({ onExit }: { onExit: () => void }) {
  const qc = useQueryClient();
  const navigate = useNavigate();
  const [step, setStep] = useState<Step>("adapter");
  const [name, setName] = useState("");
  const [adapterType, setAdapterType] = useState<AdapterType>("openai_compatible");
  const [baseUrl, setBaseUrl] = useState("");
  const [credentialRef, setCredentialRef] = useState("");
  const [created, setCreated] = useState<Provider | null>(null);

  const needsUrl = adapterType === "openai_compatible";

  const create = useMutation({
    mutationFn: () => providers.create({
      name: name.trim(), adapter_type: adapterType,
      base_url: needsUrl ? baseUrl.trim() || null : null, credential_ref: needsUrl ? credentialRef.trim() || null : null,
      enabled: false,
    }),
    onSuccess: (p) => { setCreated(p); setStep("probe"); qc.invalidateQueries({ queryKey: ["providers"] }); },
  });

  const probe = useMutation({
    mutationFn: () => providers.probe(created!.id),
    onSuccess: (p) => { setCreated(p); qc.invalidateQueries({ queryKey: ["providers"] }); },
  });

  const enable = useMutation({
    mutationFn: () => providers.edit(created!.id, created!.revision, { enabled: true }),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["providers"] }); setStep("done"); },
  });

  return (
    <AuroraWash className="rounded-(--radius-card) border border-hairline p-8 sm:p-12">
      <div className="mx-auto max-w-md">
        <Steps step={step} />

        {step === "adapter" && (
          <div className="mt-8 space-y-5">
            <div>
              <h2 className="text-xl font-semibold tracking-tight text-ink">Connect your first provider</h2>
              <p className="mt-1 text-sm text-ink-soft">A provider is an upstream the gateway routes to. Pick how it speaks.</p>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="wz-adapter">Adapter</Label>
              <Select value={adapterType} onValueChange={(v) => {
                const a = ADAPTERS.find((x) => x.value === v)!;
                setAdapterType(v as AdapterType); setBaseUrl(a.url); setCredentialRef(a.cred);
              }}>
                <SelectTrigger id="wz-adapter"><SelectValue /></SelectTrigger>
                <SelectContent>
                  {ADAPTERS.map((a) => <SelectItem key={a.value} value={a.value}>{a.label}</SelectItem>)}
                </SelectContent>
              </Select>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="wz-name">Name</Label>
              <Input id="wz-name" value={name} onChange={(e) => setName(e.target.value)} placeholder="deepseek" autoFocus />
            </div>
            <Button className="w-full" disabled={!name.trim()} onClick={() => setStep("connect")}>
              Continue <ChevronRight aria-hidden />
            </Button>
          </div>
        )}

        {step === "connect" && (
          <div className="mt-8 space-y-5">
            <div>
              <h2 className="text-xl font-semibold tracking-tight text-ink">How it connects</h2>
              <p className="mt-1 text-sm text-ink-soft">The secret stays in your environment - you point at it by name.</p>
            </div>
            {needsUrl && (
              <div className="space-y-1.5">
                <Label htmlFor="wz-url">Base URL</Label>
                <Input id="wz-url" className="font-data" value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)} />
              </div>
            )}
            {!needsUrl && <p className="text-sm text-ink-soft">This built-in adapter uses deployment-owned Spring AI endpoint, credential and client settings. This wizard only registers its routing availability.</p>}
            <fieldset disabled={!needsUrl} className="space-y-1.5">
              <Label htmlFor="wz-cred">Credential reference</Label>
              <Input id="wz-cred" className="font-data" value={credentialRef}
                onChange={(e) => setCredentialRef(e.target.value)} placeholder="env:DEEPSEEK_API_KEY" />
              <p className="text-xs text-ink-faint">Set this env var where the gateway runs. We check it exists on the next step - we never read its value.</p>
            </fieldset>
            <div className="flex gap-2">
              <Button variant="outline" onClick={() => setStep("adapter")}>Back</Button>
              <Button className="flex-1" disabled={create.isPending} onClick={() => create.mutate()}>
                {create.isPending ? "Creating..." : needsUrl ? "Create & probe" : "Create registration"}
              </Button>
            </div>
            {create.error instanceof ApiError && <p role="alert" className="text-sm text-danger">{create.error.message}</p>}
          </div>
        )}

        {step === "probe" && created && (
          <div className="mt-8 space-y-5">
            <div>
              <h2 className="text-xl font-semibold tracking-tight text-ink">Test the connection</h2>
              <p className="mt-1 text-sm text-ink-soft">An explicit one-token probe may be billable; it is advisory and does not qualify real traffic. Built-in adapters use deployment-owned health signals.</p>
            </div>
            <div className="flex items-center gap-3 rounded-(--radius-control) border border-hairline bg-ground/70 p-4">
              <span className="text-sm text-ink-soft">Status</span>
              <ProbeChip status={created.probe_status} probedAt={created.probe_at} />
            </div>
            <div className="flex gap-2">
              <Button variant="outline" disabled={!needsUrl || probe.isPending} onClick={() => probe.mutate()}>
                {probe.isPending ? "Probing..." : created.probe_status ? "Probe again" : "Run probe"}
              </Button>
              <Button className="flex-1" disabled={enable.isPending || (needsUrl && created.probe_status !== "ok")}
                onClick={() => enable.mutate()}>
                {enable.isPending ? "Enabling..." : "Enable provider"}
              </Button>
            </div>
            <button className="text-xs text-ink-faint hover:text-ink" onClick={() => enable.mutate()}>
              Enable without a passing probe -&gt;
            </button>
          </div>
        )}

        {step === "done" && created && (
          <div className="mt-8 text-center">
            <div className="mx-auto mb-4 flex size-12 items-center justify-center rounded-full bg-ok/10 text-ok">
              <Check className="size-6" aria-hidden />
            </div>
            <h2 className="text-xl font-semibold tracking-tight text-ink">{created.name} is live</h2>
            <p className="mt-1 text-sm text-ink-soft">Add models under it next - then a key, and your first request.</p>
            {/* Ruling C: the onboarding climax continues provider→model→key→send. */}
            <div className="mt-6 flex items-center justify-center gap-2">
              <Button variant="outline" onClick={onExit}>Done</Button>
              <Button onClick={() => navigate("/connect/keys")}>
                Create a key &amp; send your first request <ChevronRight aria-hidden />
              </Button>
            </div>
          </div>
        )}
      </div>
    </AuroraWash>
  );
}

function Steps({ step }: { step: Step }) {
  const order: Step[] = ["adapter", "connect", "probe", "done"];
  const labels: Record<Step, string> = { adapter: "Adapter", connect: "Connect", probe: "Probe", done: "Live" };
  const idx = order.indexOf(step);
  return (
    <div className="flex items-center justify-center gap-2">
      {order.map((s, i) => (
        <div key={s} className="flex items-center gap-2">
          <span className={`text-xs font-medium ${i <= idx ? "text-primary-deep" : "text-ink-faint"}`}>
            {labels[s]}
          </span>
          {i < order.length - 1 && <span className="text-ink-faint">|</span>}
        </div>
      ))}
    </div>
  );
}
