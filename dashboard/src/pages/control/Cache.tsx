import { useQuery } from "@tanstack/react-query";
import { control } from "@/lib/control";
import { ConfigCard, ConfigRow } from "@/components/control/ConfigEntry";

/**
 * Control › Cache — the honest read surface (P5a). The page tells the pipeline's story
 * (L1 exact → semantic match → L2 vector) with its live knobs. The cosine threshold is the
 * ONE live-tunable value in the whole config surface — its copy names the operator's
 * actuator flow (without linking or proxying it; that endpoint is network-restricted).
 */
export default function ControlCache() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const entries = q.data.cache;

  const pick = (suffix: string) => entries.filter((e) => e.key.includes(suffix));
  const l1 = pick(".l1.");
  const threshold = entries.find((e) => e.key === "pointsman.cache.modalities.text.threshold");
  const l2 = entries.filter((e) => e.key.includes(".l2.") || e.key === "pointsman.cache.model-ttl-hours");
  const general = entries.filter((e) => !l1.includes(e) && !l2.includes(e) && e !== threshold);

  return (
    <div className="space-y-5">
      <header>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Cache</h1>
        <p className="mt-1 max-w-2xl text-sm text-ink-soft">
          Two tiers: L1 answers the exact same question from process memory in microseconds;
          L2 answers paraphrases by cosine similarity over embeddings. Same question twice
          never pays twice.
        </p>
      </header>

      <ConfigCard title="The cache" entries={general} />
      <ConfigCard title="L1 — exact match, in process" entries={l1} />
      <ConfigCard title="L2 — semantic match">
        {threshold && (
          <>
            <ConfigRow entry={threshold} />
            <p data-testid="threshold-actuator-copy" className="border-b border-hairline px-4 pb-3 pt-1 text-[12px] text-ink-faint">
              Operators retune this on a running instance via the management port's
              <code className="mx-1 font-data">POST /actuator/env</code> +
              <code className="mx-1 font-data">POST /actuator/refresh</code> flow — network-restricted
              by deployment, so this page reports it rather than proxying it.
            </p>
          </>
        )}
        {l2.map((e) => <ConfigRow key={e.key} entry={e} />)}
      </ConfigCard>
    </div>
  );
}
