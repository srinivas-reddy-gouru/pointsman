import { useState } from "react";
import { Link } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { ArrowRight, FlaskConical, Gauge, Play } from "lucide-react";
import { control, type ConfigEntry } from "@/lib/control";
import { budgetForecast } from "@/lib/configStudio";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";

export function CacheSandbox({ threshold, onDraft }: { threshold?: ConfigEntry; onDraft: (entry: ConfigEntry, raw: string) => void }) {
  const [a, setA] = useState("What is the refund policy for an annual subscription?");
  const [b, setB] = useState("How can I get a refund on my yearly subscription?");
  const [trial, setTrial] = useState<number | null>(null);
  const [submitted, setSubmitted] = useState<{ a: string; b: string; n: number } | null>(null);
  const probe = useQuery({ queryKey: ["studio-cache-probe", submitted], queryFn: () => control.cacheProbe(submitted!.a, submitted!.b), enabled: submitted !== null, retry: false, refetchOnWindowFocus: false });
  const value = trial ?? (typeof threshold?.value === "number" ? threshold.value : null);
  const score = probe.data?.semantic.similarity;
  const changed = submitted && (submitted.a !== a || submitted.b !== b);
  return <section className="studio-lab" aria-label="Cache experiment">
    <div className="studio-lab-copy"><span className="studio-eyebrow"><FlaskConical className="size-4" aria-hidden /> CACHE EXPERIMENT</span><h2 className="mt-3 text-xl font-semibold tracking-tight">Similar words.<br />Same answer?</h2><p className="mt-3 text-sm leading-6 text-ink-soft">Measure a pair with the gateway's embedder, then move the threshold to explore the tradeoff.</p><p className="mt-4 text-xs leading-5 text-ink-faint">The probe sends these texts to the gateway. It does not write cache entries; a configured hosted embedder may receive them.</p></div>
    <div className="min-w-0 space-y-4">
      <div className="grid gap-3 sm:grid-cols-2">{[{ id: "studio-probe-a", label: "Incoming prompt", text: a, set: setA }, { id: "studio-probe-b", label: "Candidate prompt", text: b, set: setB }].map((f) => <label key={f.id} htmlFor={f.id} className="text-xs font-medium text-ink-soft">{f.label}<textarea id={f.id} value={f.text} onChange={(e) => f.set(e.target.value)} className="studio-textarea mt-2" /></label>)}</div>
      <div className="flex flex-wrap items-center gap-3"><Button variant="outline" disabled={!a.trim() || !b.trim() || probe.isFetching} onClick={() => setSubmitted((p) => ({ a, b, n: (p?.n ?? 0) + 1 }))}><Play aria-hidden />{probe.isFetching ? "Measuring..." : "Measure this pair"}</Button><span className="text-xs text-ink-faint">Server measurement | no configuration change</span></div>
      {probe.isError && <p role="alert" className="text-sm text-danger">The pair could not be measured. {(probe.error as Error).message}</p>}
      {changed && <p role="status" className="text-xs text-warn">Prompts changed. Measure again to get a result for this pair.</p>}
      {value !== null && <div className="rounded-xl border border-hairline bg-ground p-4"><div className="flex justify-between gap-3"><label htmlFor="studio-threshold" className="text-sm font-medium">Trial similarity threshold</label><output htmlFor="studio-threshold" className="font-data text-primary-deep">{value.toFixed(2)}</output></div>
        <input id="studio-threshold" type="range" min="0.01" max="1" step="0.01" value={value} onChange={(e) => setTrial(Number(e.target.value))} aria-valuetext={`${value.toFixed(2)} cosine threshold`} className="studio-range my-3" />
        <div className="flex justify-between text-[11px] text-ink-faint"><span>More possible matches</span><span>Stricter similarity</span></div>
        {probe.data && !changed && !probe.isFetching && <p role="status" className="mt-4 text-sm leading-6">{score == null ? `Similarity not measured: ${probe.data.semantic.outcome}.` : <>Measured score <strong className="font-data">{score.toFixed(3)}</strong> {score >= value ? "clears" : "does not clear"} this trial threshold. <span className="text-ink-soft">This compares the score only; verification and the full cache contract still apply.</span></>}</p>}
        {threshold && <div className="mt-4 flex flex-wrap items-center justify-between gap-2"><span className="text-xs text-ink-faint">Fetched threshold: {String(threshold.value)}</span><Button size="sm" variant="outline" disabled={value === threshold.value} onClick={() => onDraft(threshold, String(value))}>Add threshold to draft<ArrowRight aria-hidden /></Button></div>}
      </div>}
    </div>
  </section>;
}

export function BudgetSandbox() {
  const [cap, setCap] = useState("5000");
  const [spent, setSpent] = useState("1800");
  const [daily, setDaily] = useState("120");
  const valid = [cap, spent, daily].every((v) => v.trim() !== "" && Number.isFinite(Number(v)) && Number(v) >= 0);
  const forecast = valid ? budgetForecast(Number(cap), Number(spent), Number(daily)) : null;
  const money = (v: number) => v.toLocaleString(undefined, { style: "currency", currency: "USD", maximumFractionDigits: 0 });
  return <section className="studio-lab" aria-label="Budget planning sandbox">
    <div className="studio-lab-copy"><span className="studio-eyebrow"><Gauge className="size-4" aria-hidden /> PLANNING SANDBOX</span><h2 className="mt-3 text-xl font-semibold tracking-tight">Give spending<br />a boundary.</h2><p className="mt-3 text-sm leading-6 text-ink-soft">Move from an abstract limit to a useful plan. These are example inputs, not your account's usage.</p><Button asChild variant="link" className="mt-3 px-0"><Link to="/control/budgets">Open real budget limits<ArrowRight aria-hidden /></Link></Button></div>
    <div className="min-w-0"><div className="grid gap-3 sm:grid-cols-3">{[{ id: "plan-cap", label: "Budget (USD)", value: cap, set: setCap }, { id: "plan-spent", label: "Already spent (USD)", value: spent, set: setSpent }, { id: "plan-daily", label: "Daily spend (USD)", value: daily, set: setDaily }].map((f) => <label key={f.id} htmlFor={f.id} className="text-xs font-medium text-ink-soft">{f.label}<Input id={f.id} className="mt-2 font-data" inputMode="decimal" value={f.value} onChange={(e) => f.set(e.target.value)} /></label>)}</div>
      {!forecast ? <p role="alert" className="mt-4 text-sm text-danger">Enter a non-negative finite amount in each field.</p> : <div className="mt-5 rounded-xl border border-hairline bg-ground p-5">
        <div className="flex flex-wrap items-end justify-between gap-4"><div><p className="text-xs text-ink-soft">Remaining in this example</p><p className="mt-1 font-data text-3xl tracking-tight">{money(forecast.remaining)}</p></div><p className="text-right text-xs leading-5 text-ink-soft">{forecast.days === null ? "No daily spend assumed" : <><strong className="font-data text-lg text-ink">{Math.min(forecast.days, 99999).toLocaleString(undefined, { maximumFractionDigits: 1 })}{forecast.days > 99999 ? "+" : ""} days</strong><br />at the assumed daily spend</>}</p></div>
        <div className="mt-5 h-2 overflow-hidden rounded-full bg-surface" role="meter" aria-label="Example budget used" aria-valuemin={0} aria-valuemax={100} aria-valuenow={forecast.usedPercent}><div className="h-full rounded-full bg-primary transition-[width] duration-(--duration-fast)" style={{ width: `${forecast.usedPercent}%` }} /></div>
        <p className="mt-3 text-xs text-ink-faint">Simple arithmetic; excludes pending reservations, price changes and budget resets.</p>
      </div>}
    </div>
  </section>;
}
