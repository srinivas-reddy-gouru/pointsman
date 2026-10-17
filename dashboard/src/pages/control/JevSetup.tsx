import { jevConfiguration, draftFromBaseline, reviewedJevYaml, type JevBaseline, verifyJevReferences } from "@/lib/jevConfiguration";
import { JevRankings } from "@/components/workspace/JevRankings";
import { useAuth } from "@/auth/AuthContext";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { models } from "@/lib/registry";
import { jevYaml, evaluateJev, type JevDraft, ADVANCED_JEV_LIMITS } from "@/lib/jevSetup";
import { downloadText } from "@/lib/delivery";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function JevSetup() {
  const { me } = useAuth();
  const [draft, setDraft] = useState<JevDraft>({
    model: "jev-1.13.0",
    endpoint: "https://api.typesafe.ai/v1/systemone",
    tenants: "",
    timeout: "750",
    confidence: "0.8",
    rankings: {},
    consent: false,
  });
  const selectedIds = [...new Set(Object.values(draft.rankings).flatMap(v => v.split(",").filter(Boolean)))].sort();
  const registry = useQuery({
    queryKey: ["models", "availability", selectedIds],
    queryFn: () => models.availableIds(selectedIds),
    enabled: me?.role === "ADMIN",
  });
  const baselineQuery=useQuery({queryKey:["jev-baseline"],queryFn:jevConfiguration.baseline,enabled:me?.role==="ADMIN",refetchOnWindowFocus:false});
  const [baseline,setBaseline]=useState<JevBaseline|null>(null);
  const [mode,setMode]=useState<"starter"|"deployed">("starter");
  const [reviewing,setReviewing]=useState(false);
  const [yaml, setYaml] = useState("");
  const [error, setError] = useState("");
  const [evaluation, setEvaluation] = useState<ReturnType<
    typeof evaluateJev
  > | null>(null);
  const [evaluationError, setEvaluationError] = useState("");
  const change = (patch: Partial<JevDraft>) => {
    setDraft((d) => ({ ...d, ...patch }));
    setYaml("");
    setError("");
  };
  const rankingAvailable = Object.values(draft.rankings)
    .flatMap((v) => v.split(",").filter(Boolean))
    .every((id) => registry.data?.includes(id));
  if (me?.role !== "ADMIN")
    return (
      <p role="alert">This setup workspace requires a gateway administrator.</p>
    );
  return (
    <div className="space-y-6">
      <header>
        <Link to="/control/readiness" className="text-sm text-primary-deep">Operational readiness</Link>
        <PageTitle page="jev">Jev task routing</PageTitle>
        <p className="text-xs text-warn my-2">Experimental | Local configuration draft</p>
        <p className="text-sm text-ink-soft">
          Build task-specific preferences from your model library. Review and export a local draft; this workspace does not change the running gateway.
        </p>
      </header>
      <section className="collection-toolbar">
        <h2 className="font-semibold">
          Observed configuration:{" "}
          {baselineQuery.isError ? "unavailable" : baselineQuery.data?.state ?? "not observed"}
        </h2>
        <p className="mt-2 text-sm">
          Enabling Jev permits accepted conversation text to leave the gateway
          for the classifier. It requires an explicit tenant allowlist, a secret
          and task rankings. It does not grant model access or bypass budgets.
        </p>
        <p className="mt-2 text-xs">
          New setup starts with explicit unmeasured defaults. Edit deployed configuration loads an authorized baseline and exports only intentional changes. Unknown current values remain unknown.
        </p>
      </section>
      <section className="collection-toolbar space-y-3"><div className="flex flex-wrap gap-2"><Button variant="outline" onClick={()=>{setMode("starter");setBaseline(null);setYaml("");}}>New setup (starter template)</Button><Button variant="outline" disabled={!baselineQuery.data} onClick={()=>{const b=baselineQuery.data!;setBaseline(b);setDraft(draftFromBaseline(b));setMode("deployed");setYaml("");}}>Edit deployed configuration</Button></div>
      {mode==="deployed"&&<Button variant="outline" disabled={baselineQuery.isFetching} onClick={async()=>{const fresh=await baselineQuery.refetch();if(fresh.data&&!fresh.isError){setBaseline(fresh.data);setDraft(draftFromBaseline(fresh.data));setYaml("");setError("");}else setError("Could not load a fresh baseline. Your local draft is retained.");}}>Reload baseline and replace local draft</Button>}
      {mode==="deployed"&&<p className="text-xs">Reload deliberately replaces local edits. A stale review leaves your current fields intact until you choose to reload.</p>}
      <p className="text-sm">{mode==="starter"?"Starter template; does not represent current deployment.":`Editing baseline ${baseline?.revision.slice(0,12)}; ${baseline?.state}; ${baseline?.source}`}</p>
      <p className="text-xs">Credential: {baselineQuery.data?baselineQuery.data.credentialPresent?"present on this instance":"not provisioned on this instance":"presence unknown"}. Keep values in the secret manager; deployed drafts preserve its existing binding.</p>
      {baselineQuery.isError&&<QueryProblem title="Current Jev configuration unavailable; starter template only" onRetry={()=>void baselineQuery.refetch()} />}
      <label className="text-sm flex gap-2"><input type="checkbox" checked={draft.enabled??true} onChange={e=>change({enabled:e.target.checked})}/>Enable conversation export to classifier in this draft</label></section>
      {registry.isError && (
        <QueryProblem
          title="Could not verify Jev setup context"
          onRetry={() => {
            void baselineQuery.refetch();
            void registry.refetch();
          }}
        />
      )}
      <div className="space-y-5">
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">
            1. Prepare bounded classifier access
          </h2>
          <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
          {(
            [
              ["model", "Pinned classifier model"],
              ["endpoint", "Classifier endpoint"],
              ["tenants", "Allowed tenant identifiers"],
              ["timeout", "Total timeout (ms)"],
              ["confidence", "Minimum confidence"],
            ] as const
          ).map(([key, label]) => (
            <label className="block text-sm" key={key}>
              {label}
              <input
                className="studio-select mt-2 block w-full"
                value={draft[key]}
                onChange={(e) => change({ [key]: e.target.value })}
              />
            </label>
          ))}
          </div>
          <p className="text-xs">
            Provision JEV_API_KEY through your deployment secret manager. Never
            enter its value in this form. Review the per-process limits included
            in the exported YAML.
          </p>
          <label className="block text-sm leading-6">
            <input
              type="checkbox"
              checked={draft.consent}
              onChange={(e) => change({ consent: e.target.checked })}
            />{" "}
            I have reviewed classifier data transfer for these tenants.
          </label>
        </section>
        <details className="collection-toolbar"><summary className="cursor-pointer font-medium">Advanced classifier limits</summary><div className="grid gap-4 mt-4 sm:grid-cols-2">{ADVANCED_JEV_LIMITS.map(key=><label className="text-sm" key={key}>{key.replaceAll("-"," ")}{key.endsWith("-ms")?" (ms)":key.endsWith("-bytes")?" (bytes)":""}<input type="number" min={1} className="studio-select w-full mt-1" value={draft.limits?.[key]??({"connect-timeout-ms":250,"max-concurrent":4,"requests-per-minute":600,"max-calls-per-process":10000,"breaker-failures":5,"breaker-open-ms":10000,"max-input-characters":8000,"max-messages":32,"max-request-bytes":16384,"max-response-bytes":16384} as Record<string,number>)[key]} onChange={e=>change({limits:{...draft.limits,[key]:e.target.value}})}/></label>)}</div><p className="text-xs mt-3">Calls/process resets with the process; it is neither a durable dollar budget nor a cluster-wide quota. Connection timeout cannot exceed total timeout. Probability tolerance: {draft.probabilityTolerance??0.000001} (read-only protocol setting).</p></details>
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">2. Rank models by task</h2>
          <p className="text-xs">
            Add models, then move them into preferred order. Rankings use model
            IDs, not provider names; duplicate model IDs across providers follow
            the eligible candidate order. Unconfigured tasks fall back.
          </p>
          <JevRankings models={[]} remote availableIds={registry.data} rankings={draft.rankings}
            onChange={(rankings) => change({ rankings })} />
          <Button
            disabled={
              reviewing || !registry.data || registry.isError
            }
            onClick={async () => {
              setReviewing(true);
              try {
                const exact=await verifyJevReferences(draft);
                jevYaml(draft,exact);
                if(mode==="deployed") {if(!baseline)throw new Error("Load a deployed baseline first.");const result=await jevConfiguration.review(baseline,draft);setYaml(reviewedJevYaml(result));}
                else setYaml(jevYaml(draft,exact));
                setError("");
              }catch(e){setYaml("");setError((e as Error).message);}finally{setReviewing(false);}
            }}
          >
            Review Jev configuration
          </Button>
        </section>
      </div>
      {error && (
        <p role="alert" className="text-danger">
          {error}
        </p>
      )}
      {yaml && (
        <section className="collection-toolbar space-y-3">
          <h2 className="font-semibold">Reviewed local draft</h2>
          <textarea
            aria-label="Jev YAML"
            readOnly
            value={yaml}
            className="w-full h-80 font-data text-xs p-4 border border-hairline rounded-xl"
          />
          <Button
            disabled={
              registry.isError ||
              registry.isFetching ||
              !rankingAvailable
            }
            onClick={async()=>{try{const exact=await verifyJevReferences(draft);jevYaml(draft,exact);const output=mode==="deployed"?reviewedJevYaml(await jevConfiguration.review(baseline!,draft)):jevYaml(draft,exact);downloadText("pointsman-jev.yml",output,"application/yaml");}catch(e){setYaml("");setError((e as Error).message);}}}
          >
            Download Jev draft
          </Button>
          <p className="text-xs">
            Merge and validate this on your gateway version, set the secret,
            restart, then configure a routing group with strategy jev. Timeout,
            abstention, disabled/denied tenants and classifier failure use the
            eligible fallback path; they do not widen eligibility.
          </p>
          <Link
            className="block text-primary-deep text-sm"
            to="/control/routing?tab=groups"
          >
            Create a Jev routing group
          </Link>
        </section>
      )}
      <section className="collection-toolbar space-y-4">
        <h2 className="font-semibold">3. Evaluate measured results</h2>
        <p className="text-sm">
          Use representative code, summarization, extraction, chat, reasoning
          and knowledge cases, plus unknown, adversarial, oversized and failure
          cases. Label expected tasks independently before testing. Compare
          classifier-on/off routes and provider answer quality separately.
        </p>
        <p className="text-xs">
          Import a measured JSON artifact; processing is local and sends no
          prompts. This measures task classification and classifier overhead,
          not answer quality or end-to-end routing benefit. Imported provenance
          is reported, not independently authenticated.
        </p>
        <Button
          variant="outline"
          onClick={() =>
            downloadText(
              "jev-evaluation-template.json",
              JSON.stringify(
                {
                  schema: "pointsman-jev-evaluation/v1",
                  source: "REPLACE with run ID, candidate and corpus version",
                  rows: [],
                  row_format: {
                    id: "case-id",
                    expected: "code",
                    predicted: "code or null",
                    classifier_latency_ms: "measured number",
                    classifier_cost_usd: "measured number or null",
                    error: "error message or null",
                  },
                },
                null,
                2,
              ),
            )
          }
        >
          Download artifact template
        </Button>
        <label className="block text-sm">
          Measured evaluation JSON
          <input
            type="file"
            accept=".json"
            className="block mt-2 text-xs"
            onChange={async (e) => {
              const f = e.target.files?.[0];
              if (!f) return;
              try {
                if (f.size > 1_000_000)
                  throw new Error("Evaluation exceeds 1 MB.");
                setEvaluation(evaluateJev(await f.text()));
                setEvaluationError("");
              } catch (err) {
                setEvaluation(null);
                setEvaluationError((err as Error).message);
              }
              e.target.value = "";
            }}
          />
        </label>
        {evaluationError && (
          <p role="alert" className="text-danger">
            {evaluationError}
          </p>
        )}
        {evaluation && (
          <div className="space-y-2 text-sm" role="status">
            <p>Imported source: {evaluation.source}</p>
            <p>
              {evaluation.total} cases | {evaluation.classified} classified |{" "}
              {evaluation.correct} correct | {evaluation.errors} errors
            </p>
            <p>
              All-case task accuracy:{" "}
              {((100 * evaluation.correct) / evaluation.total).toFixed(1)}% |
              Classification coverage:{" "}
              {((100 * evaluation.classified) / evaluation.total).toFixed(1)}%
            </p>
            <p>
              Classifier p95: {evaluation.p95} ms | Total classifier cost:{" "}
              {evaluation.cost === null
                ? "Unavailable (at least one cost missing)"
                : `$${evaluation.cost.toFixed(6)}`}
            </p>
            {evaluation.perTask
              .filter((t) => t.total > 0)
              .map((t) => (
                <p key={t.task}>
                  {t.task}: {t.correct}/{t.total} correct
                </p>
              ))}
            <p className="text-xs">
              No automatic pass threshold. Define acceptance against your
              workload before running. This import does not qualify the gateway.
            </p>
          </div>
        )}
      </section>
    </div>
  );
}
