import { JevRankings } from "@/components/workspace/JevRankings";
import { useAuth } from "@/auth/AuthContext";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { control } from "@/lib/control";
import { models } from "@/lib/registry";
import { jevYaml, evaluateJev, type JevDraft } from "@/lib/jevSetup";
import { downloadText } from "@/lib/delivery";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function JevSetup() {
  const { me } = useAuth();
  const q = useQuery({
    queryKey: ["control-effective"],
    queryFn: control.effective,
    enabled: me?.role === "ADMIN",
  });
  const registry = useQuery({
    queryKey: ["models"],
    queryFn: models.list,
    enabled: me?.role === "ADMIN",
  });
  const [draft, setDraft] = useState<JevDraft>({
    model: "jev-1.13.0",
    endpoint: "https://api.typesafe.ai/v1/systemone",
    tenants: "",
    timeout: "750",
    confidence: "0.8",
    rankings: {},
    consent: false,
  });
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
    .every((id) => registry.data?.some((m) => m.enabled && m.model_id === id));
  const enabled = q.data?.routing.find(
    (e) => e.key === "pointsman.jev.enabled",
  )?.value;
  if (me?.role !== "ADMIN")
    return (
      <p role="alert">This setup workspace requires a gateway administrator.</p>
    );
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="jev">Jev task routing</PageTitle>
        <p className="text-xs text-warn my-2">Experimental | Local configuration draft</p>
        <p className="text-sm text-ink-soft">
          Build task-specific preferences from your model library. Review and export a local draft; this workspace does not change the running gateway.
        </p>
      </header>
      <section className="collection-toolbar">
        <h2 className="font-semibold">
          Observed configuration:{" "}
          {q.isError
            ? "unavailable"
            : enabled === true
              ? "Jev enabled"
              : enabled === false
                ? "Jev disabled"
                : "not reported"}
        </h2>
        <p className="mt-2 text-sm">
          Enabling Jev permits accepted conversation text to leave the gateway
          for the classifier. It requires an explicit tenant allowlist, a secret
          and task rankings. It does not grant model access or bypass budgets.
        </p>
        <p className="mt-2 text-xs">
          The form starts with this gateway version's defaults, not a copy of
          every deployed setting. Inspect and merge the draft. Edits are held
          only on this page.
        </p>
      </section>
      {(q.isError || registry.isError) && (
        <QueryProblem
          title="Could not verify Jev setup context"
          onRetry={() => {
            void q.refetch();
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
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">2. Rank models by task</h2>
          <p className="text-xs">
            Add models, then move them into preferred order. Rankings use model
            IDs, not provider names; duplicate model IDs across providers follow
            the eligible candidate order. Unconfigured tasks fall back.
          </p>
          <JevRankings models={registry.data ?? []} rankings={draft.rankings}
            onChange={(rankings) => change({ rankings })} />
          <Button
            disabled={
              !q.data || q.isError || !registry.data || registry.isError
            }
            onClick={() => {
              try {
                setYaml(
                  jevYaml(
                    draft,
                    registry
                      .data!.filter((m) => m.enabled)
                      .map((m) => m.model_id),
                  ),
                );
                setError("");
              } catch (e) {
                setYaml("");
                setError((e as Error).message);
              }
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
              q.isError ||
              registry.isError ||
              registry.isFetching ||
              !rankingAvailable
            }
            onClick={() =>
              downloadText(
                "pointsman-jev.yml",
                jevYaml(
                  draft,
                  registry
                    .data!.filter((m) => m.enabled)
                    .map((m) => m.model_id),
                ),
                "application/yaml",
              )
            }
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
