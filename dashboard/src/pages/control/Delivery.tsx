import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { LocalReview } from "@/components/workspace/LocalReview";
import { SearchableSelect } from "@/components/workspace/SearchableSelect";
import { useAuth } from "@/auth/AuthContext";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { control } from "@/lib/control";
import {
  flattenConfig,
  SETTING_GUIDES,
  settingTitle,
} from "@/lib/configStudio";
import {
  compareRelease,
  makeRelease,
  readRelease,
  releaseYaml,
  downloadText,
  type ReleasePlan,
} from "@/lib/delivery";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function Delivery() {
  const { me } = useAuth();
  const q = useQuery({
    queryKey: ["control-effective"],
    queryFn: control.effective,
    enabled: me?.role === "ADMIN",
  });
  const [name, setName] = useState("");
  const [key, setKey] = useState("");
  const [raw, setRaw] = useState("");
  const [plan, setPlan] = useState<ReleasePlan | null>(null);
  const [error, setError] = useState("");
  const [check, setCheck] = useState<ReturnType<typeof compareRelease> | null>(
    null,
  );
  const [direction, setDirection] = useState<"before" | "after">("after");
  const [checkedAt, setCheckedAt] = useState("");
  const rows = q.data ? flattenConfig(q.data) : [];
  const coverage=useCollection(rows,e=>`${e.key} ${e.mutability}`);
  const editable = rows.filter((e) => SETTING_GUIDES[e.key]);
  function review() {
    try {
      if (!q.data || q.isError) throw new Error("Refresh the baseline first.");
      setPlan(makeRelease(q.data, key, raw, name));
      setError("");
      setCheck(null);
    } catch (e) {
      setError((e as Error).message);
    }
  }
  async function verify() {
    setError("");
    setCheck(null);
    const fresh = await q.refetch();
    if (fresh.error || !fresh.data) {
      setError(
        "Verification failed: current effective values could not be read.",
      );
      return;
    }
    if (plan) {
      setCheck(compareRelease(plan, fresh.data, direction));
      setCheckedAt(new Date().toISOString());
    }
  }
  if (me?.role !== "ADMIN")
    return (
      <p role="alert">This setup workspace requires a gateway administrator.</p>
    );
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="delivery">Configuration delivery</PageTitle>
        <p className="text-sm text-ink-soft">
          Review a change, carry its baseline and rollback values, then verify
          the deployed result.
        </p>
      </header>
      <section className="collection-toolbar">
        <h2 className="font-semibold">File-managed gateway</h2>
        <p className="mt-2 text-sm leading-6">
          This workspace does not restart or deploy your gateway. Export a
          reviewed package, apply it through your deployment process, then
          compare a fresh read with the expected values. Live database-backed
          guardrail changes remain in their dedicated editor.
        </p>
        <Link
          className="mt-3 block text-primary-deep text-sm"
          to="/control/studio"
        >
          Open Configuration Studio
        </Link>
      </section>
      {q.isError && (
        <QueryProblem
          title="Could not read the deployment baseline"
          onRetry={() => void q.refetch()}
        />
      )}
      <div className="grid gap-5 xl:grid-cols-2">
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">1. Prepare a change</h2>
          <label className="block text-sm">
            Change name
            <input
              className="studio-select mt-2 block w-full"
              value={name}
              onChange={(e) => {
                setName(e.target.value);
                setPlan(null);
                setCheck(null);
              }}
            />
          </label>
          <div className="block text-sm">
            Setting
            <SearchableSelect label="Setting" value={key} onChange={v => {
              setKey(v); setRaw(String(rows.find(r => r.key === v)?.value ?? "")); setPlan(null); setCheck(null);
            }} options={[{ value: "", label: "Choose a supported setting" }, ...editable.map(e => ({ value: e.key, label: settingTitle(e.key) }))]} />
          </div>
          <label className="block text-sm">
            Desired value
            {typeof rows.find((e) => e.key === key)?.value === "boolean" ? (
              <select
                className="studio-select mt-2 block w-full"
                value={raw}
                onChange={(e) => {
                  setRaw(e.target.value);
                  setPlan(null);
                  setCheck(null);
                }}
              >
                <option value="true">On</option>
                <option value="false">Off</option>
              </select>
            ) : (
              <input
                type="number"
                className="studio-select mt-2 block w-full"
                value={raw}
                onChange={(e) => {
                  setRaw(e.target.value);
                  setPlan(null);
                  setCheck(null);
                }}
              />
            )}
          </label>
          <Button disabled={!q.data || q.isError || !key} onClick={review}>
            Review delivery package
          </Button>
        </section>
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">Resume a reviewed package</h2>
          <p className="text-xs">
            Import the JSON review exported here. Files are processed locally;
            no configuration is applied. The package contains effective values,
            not secrets or your full deployment configuration.
          </p>
          <label className="block text-sm">
            Review JSON
            <input
              type="file"
              accept=".json,application/json"
              className="mt-2 block w-full text-xs"
              onChange={async (e) => {
                const f = e.target.files?.[0];
                if (!f) return;
                try {
                  if (f.size > 100_000)
                    throw new Error("Release file exceeds 100 KB.");
                  setPlan(readRelease(await f.text()));
                  setCheck(null);
                  setError("");
                } catch (err) {
                  setPlan(null);
                  setCheck(null);
                  setError((err as Error).message);
                }
                e.target.value = "";
              }}
            />
          </label>
        </section>
      </div>
      {error && (
        <p role="alert" className="text-danger">
          {error}
        </p>
      )}
      {plan && (
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">2. Review: {plan.name}</h2>
          <LocalReview rows={plan.changes} label="delivery changes" describe={c => ({ id: c.key, text: `${c.key} ${c.before} ${c.after}`, operation: c.activation })}>{c => (
            <p key={c.key} className="text-sm break-all">
              <strong>{settingTitle(c.key)}</strong>: {String(c.before)} to{" "}
              {String(c.after)} |{" "}
              {c.activation === "boot"
                ? "Restart required"
                : c.activation === "refreshable"
                  ? "Operator refresh required"
                  : "Use the supported runtime editor"}
            </p>
          )}</LocalReview>
          <div className="flex flex-wrap gap-2">
            <Button
              onClick={() =>
                downloadText(
                  "pointsman-review.json",
                  JSON.stringify(plan, null, 2),
                )
              }
            >
              Download review
            </Button>
            <Button
              variant="outline"
              onClick={() =>
                downloadText(
                  "pointsman-change.yml",
                  releaseYaml(plan, "after"),
                  "application/yaml",
                )
              }
            >
              Download change YAML
            </Button>
            <Button
              variant="outline"
              onClick={() =>
                downloadText(
                  "pointsman-rollback.yml",
                  releaseYaml(plan, "before"),
                  "application/yaml",
                )
              }
            >
              Download rollback values
            </Button>
          </div>
          <ol className="list-decimal pl-5 text-sm space-y-2">
            <li>
              Preserve the full authoritative file, environment overrides and
              deployed image version in your version control/deployment system.
            </li>
            <li>
              Check the baseline still matches. Merge the partial values into
              the authoritative source, validate on the target gateway version,
              and use a controlled rollout.
            </li>
            <li>
              Verify effective values and health after activation. If health
              regresses, restore the prior source and image through the same
              deployment process.
            </li>
          </ol>
          <p className="text-xs">
            Rollback values alone cannot restore deleted fields, secret material
            or deployment settings. This is not an automatic or atomic
            deployment system.
          </p>
          <h2 className="font-semibold">3. Verify effective values</h2>
          <label className="text-sm">
            Compare against
            <select
              className="studio-select ml-3"
              value={direction}
              onChange={(e) => {
                setDirection(e.target.value as "before" | "after");
                setCheck(null);
              }}
            >
              <option value="after">Desired change</option>
              <option value="before">Original baseline / rollback</option>
            </select>
          </label>
          <Button disabled={q.isFetching} onClick={() => void verify()}>
            Fetch and compare
          </Button>
          {check && (
            <div role="status">
              <p className="font-medium">
                {check.every((c) => c.match)
                  ? "All reviewed values match"
                  : "Configuration differs or a value is unavailable"}
              </p>
              <p className="text-xs">
                Read at {checkedAt}. This proves value equality only, not
                workload health or deployment provenance.
              </p>
              <LocalReview rows={check} label="verification changes" describe={c => ({ id: c.key, text: c.key })}>{c => (
                <p key={c.key} className="text-xs break-all mt-2">
                  {c.key}: expected {String(c.expected)}, observed{" "}
                  {c.actual === undefined ? "unavailable" : String(c.actual)} -{" "}
                  {c.match ? "match" : "mismatch"}
                </p>
              )}</LocalReview>
            </div>
          )}
        </section>
      )}
      <section className="collection-toolbar">
        <h2 className="font-semibold">Configuration coverage</h2>
        <p className="text-xs my-3">
          The gateway reports {rows.length} projected fields. This is not the
          complete YAML schema. Infrastructure and secrets remain
          deployment-owned.
        </p>
        <CollectionBrowser collection={coverage} label="configuration coverage" />
        <div className="overflow-x-auto">
          <table className="console-table w-full text-left text-xs">
            <thead>
              <tr>
                <th>Setting</th>
                <th>Activation</th>
                <th>Authoring</th>
              </tr>
            </thead>
            <tbody>
              {coverage.visible.map((e) => (
                <tr key={e.key}>
                  <td>
                    {settingTitle(e.key)}
                    <code className="block text-[10px]">{e.key}</code>
                  </td>
                  <td>{e.mutability}</td>
                  <td>
                    {SETTING_GUIDES[e.key]
                      ? "Reviewed scalar export"
                      : e.key === "pointsman.routing.groups"
                        ? "Routing group builder"
                        : e.mutability === "live"
                          ? "Dedicated editor / API"
                          : "Inspect only; deployment-owned or derived"}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
