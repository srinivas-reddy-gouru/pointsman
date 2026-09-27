import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { models, providers } from "@/lib/registry";
import { observe } from "@/lib/observe";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function GetStarted() {
  const { me } = useAuth();
  const admin = me?.role === "ADMIN";
  const p = useQuery({
    queryKey: ["providers"],
    queryFn: providers.list,
    enabled: admin,
  });
  const m = useQuery({
    queryKey: ["models"],
    queryFn: models.list,
    enabled: admin,
  });
  const [input, setInput] = useState("");
  const [id, setId] = useState<number | null>(null);
  const request = useQuery({
    queryKey: ["onboarding-request", id, me?.accountId],
    queryFn: () => observe.request(id!),
    enabled: id !== null,
    retry: false,
  });
  const providerCount = p.isError
    ? null
    : p.data?.filter((x) => x.enabled).length;
  const modelCount =
    m.isSuccess && p.isSuccess && !m.isError && !p.isError
      ? m.data.filter(
          (x) =>
            x.enabled &&
            p.data.some((v) => v.name === x.provider_name && v.enabled),
        ).length
      : undefined;
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="providers">Your first verified request</PageTitle>
        <p className="text-sm text-ink-soft">
          Connect a provider, choose a model, issue a scoped key, test
          explicitly, then inspect the recorded outcome.
        </p>
      </header>
      {(p.isError || m.isError) && (
        <QueryProblem
          title="Could not verify setup inventory"
          onRetry={() => {
            void p.refetch();
            void m.refetch();
          }}
        />
      )}
      <div className="grid gap-4 md:grid-cols-2">
        {[
          {
            step: "01",
            title: "Connect a provider",
            detail: admin
              ? providerCount === undefined || providerCount === null
                ? "Inventory unavailable or loading"
                : `${providerCount} enabled providers; enabled does not mean healthy`
              : "Ask a gateway administrator to configure providers.",
            path: admin ? "/connect/providers" : "/connect/catalog",
            action: admin ? "Configure provider" : "Inspect available models",
          },
          {
            step: "02",
            title: "Register a model",
            detail: admin
              ? modelCount === undefined || modelCount === null
                ? "Inventory unavailable or loading"
                : `${modelCount} enabled models on enabled providers; verify capabilities and prices`
              : "Use a model visible to your authorized key.",
            path: admin ? "/connect/models" : "/connect/catalog",
            action: "Choose models",
          },
          {
            step: "03",
            title: "Issue a scoped key",
            detail:
              "Choose organization/application access and limits. Copy the secret when it is issued; this guide never stores it.",
            path: "/connect/keys",
            action: "Open API keys",
          },
          {
            step: "04",
            title: "Send an explicit test",
            detail:
              "Playground sends a real provider request with your key. Review its cost and data transfer before sending. Provider probing also makes a real call.",
            path: "/connect/playground",
            action: "Open Playground",
          },
        ].map((s) => (
          <section key={s.step} className="collection-toolbar space-y-3">
            <span className="studio-eyebrow">{s.step}</span>
            <h2 className="text-lg font-semibold">{s.title}</h2>
            <p className="text-sm leading-6 text-ink-soft">{s.detail}</p>
            <Button asChild variant="outline">
              <Link to={s.path}>{s.action}</Link>
            </Button>
          </section>
        ))}
      </div>
      <section className="collection-toolbar space-y-4">
        <h2 className="font-semibold">5. Verify a recorded outcome</h2>
        <p className="text-sm">
          Find the test in Requests and inspect its ledger ID. This guide checks
          that exact record; it never marks a request successful because you
          clicked a setup step.
        </p>
        <Button asChild variant="outline">
          <Link to="/observe/requests">Find the request</Link>
        </Button>
        <form
          className="flex gap-3 flex-wrap items-end"
          onSubmit={(e) => {
            e.preventDefault();
            const n = Number(input);
            if (Number.isSafeInteger(n) && n > 0) setId(n);
          }}
        >
          <label className="text-xs">
            Ledger request ID
            <input
              className="studio-select mt-2 block"
              value={input}
              onChange={(e) => {
                setInput(e.target.value);
                setId(null);
              }}
            />
          </label>
          <Button
            disabled={
              !/^\d+$/.test(input) ||
              Number(input) < 1 ||
              !Number.isSafeInteger(Number(input))
            }
          >
            Verify request
          </Button>
        </form>
        {request.isError && (
          <QueryProblem
            title="That request could not be verified"
            onRetry={() => void request.refetch()}
          />
        )}
        {request.data && !request.isError && (
          <div role="status">
            <p>
              {request.data.status != null &&
              request.data.status >= 200 &&
              request.data.status < 300
                ? "Successful ledger outcome verified"
                : "This record does not prove a successful request"}
            </p>
            <p className="text-xs">
              {request.data.model ?? "Model unrecorded"} | HTTP{" "}
              {request.data.status ?? "unrecorded"} | {request.data.created_at}
            </p>
            <Link
              className="text-sm text-primary-deep"
              to={`/observe/investigate?id=${request.data.id}`}
            >
              Investigate this record
            </Link>
          </div>
        )}
      </section>
    </div>
  );
}
