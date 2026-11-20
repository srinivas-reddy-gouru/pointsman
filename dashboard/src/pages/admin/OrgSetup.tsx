import { LocalReview } from "@/components/workspace/LocalReview";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Check, ChevronRight, Copy, TriangleAlert } from "lucide-react";
import { cn } from "@/lib/utils";
import { organizationNames } from "@/lib/identityLookup";
import {
  applySetup, asHandoverText, EXAMPLE_SETUP, parseSetup, planSetup,
  type PlanNode, type SetupPlan, type SetupResult,
} from "@/lib/orgSetup";

/**
 * Admin > Set up an organization - the whole tree from one document.
 *
 * <p>The third onboarding surface, and the one that builds STRUCTURE. Onboard people creates
 * console sign-ins; Add a team adds people to ONE app that already exists. Standing up a new
 * customer meant creating an organization by hand, then an app, then opening the team dialog inside
 * it, then repeating - with the shape of the result living only in whoever did it.
 *
 * <p>Compose / plan / apply, the shape the registry import proved here and Onboard people reuses.
 * The important difference is stated on the page rather than left to be discovered: the registry
 * import is atomic because the SERVER plans and applies in one transaction, and this is not, because
 * there is no bulk endpoint behind any of these creates. See {@code lib/orgSetup.ts}.
 */

type Step = "compose" | "review" | "done";

const KIND_LABEL: Record<PlanNode["kind"], string> = {
  org: "organization", app: "app", user: "person", "user-key": "key", "app-key": "app key",
};

export default function OrgSetup() {
  const qc = useQueryClient();
  const [step, setStep] = useState<Step>("compose");
  const [text, setText] = useState(EXAMPLE_SETUP);
  const [parseError, setParseError] = useState<string | null>(null);
  const [plan, setPlan] = useState<SetupPlan | null>(null);
  const [results, setResults] = useState<SetupResult[]>([]);
  const [running, setRunning] = useState(false);

  async function review() {
    try {
      const doc = parseSetup(text);
      setParseError(null);
      const names = doc.organizations.map(o => o.name);
      const matches = await organizationNames(names);
      if (new Set(matches.map(o => o.name.toLowerCase())).size !== matches.length) throw new Error("Ambiguous organization name. Resolve duplicate names before reviewing this setup.");
      setPlan(planSetup(doc, matches));
      setStep("review");
    } catch (e) {
      setParseError(e instanceof Error ? e.message : "the document could not be read");
      setPlan(null);
    }
  }

  async function apply() {
    if (!plan || plan.creates === 0) return;
    setRunning(true);
    setResults([]);
    const out = await applySetup(plan, setResults);
    setResults(out);
    setRunning(false);
    setStep("done");
    qc.invalidateQueries({ queryKey: ["orgs"] });
  }

  return (
    <div className="mx-auto max-w-[1080px]">
      <header className="mb-4">
        <PageTitle page="setup" className="text-[23px] font-semibold tracking-tight text-ink">Set up an organization</PageTitle>
        <p className="mt-1 max-w-[72ch] text-[13.5px] text-ink-soft">
          Describe a customer's organizations, apps, people and keys in one document, review exactly
          what it would create, then create it. The document is reviewable before it runs and can be
          kept beside the rest of that customer's configuration.
        </p>
      </header>

      <Rail step={step} />

      {step === "compose" && (
        <Compose text={text} setText={setText} error={parseError} onReview={review}
          orgsUnavailable={false} />
      )}
      {step === "review" && plan && (
        <Review plan={plan} running={running} results={results}
          onBack={() => setStep("compose")} onApply={apply} />
      )}
      {step === "done" && (
        <Done results={results} onAgain={() => {
          setStep("compose"); setPlan(null); setResults([]);
        }} />
      )}
    </div>
  );
}

function Rail({ step }: { step: Step }) {
  const steps: [Step, string][] = [
    ["compose", "Describe it"], ["review", "Check the plan"], ["done", "Hand out keys"],
  ];
  const index = steps.findIndex(([s]) => s === step);
  return (
    <ol className="mb-5 flex flex-wrap items-center gap-2">
      {steps.map(([s, label], i) => (
        <li key={s} className="flex items-center gap-2">
          <span className={cn("flex size-5 items-center justify-center rounded-full text-[11px] font-semibold",
            i < index ? "bg-ok text-white" : i === index ? "bg-primary text-white" : "bg-surface text-ink-faint")}>
            {i < index ? <Check className="size-3" /> : i + 1}
          </span>
          <span className={cn("text-[12.5px]", i === index ? "font-medium text-ink" : "text-ink-faint")}>
            {label}
          </span>
          {i < steps.length - 1 && <span aria-hidden className="ml-1 w-6 border-t border-hairline" />}
        </li>
      ))}
    </ol>
  );
}

/* ── step 1 ─────────────────────────────────────────────────────────────── */

function Compose({ text, setText, error, onReview, orgsUnavailable }: {
  text: string; setText: (v: string) => void; error: string | null;
  onReview: () => void; orgsUnavailable: boolean;
}) {
  return (
    <div className="grid gap-4 lg:grid-cols-[1fr_320px]">
      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
        <label className="mb-1.5 block text-[12.5px] font-medium text-ink" htmlFor="setup-doc">
          The document
        </label>
        <textarea id="setup-doc" data-testid="setup-doc" value={text} spellCheck={false}
          onChange={(e) => setText(e.target.value)} rows={20}
          className="w-full resize-y rounded-(--radius-control) border border-hairline bg-surface px-3 py-2.5 font-data text-[12px] leading-relaxed text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
        {error && (
          <p data-testid="setup-parse-error"
            className="mt-2 flex items-start gap-2 rounded-(--radius-control) bg-danger/[0.07] px-3 py-2 text-[12px] leading-relaxed text-danger">
            <TriangleAlert aria-hidden className="mt-0.5 size-3.5 flex-none" />
            <span>{error}</span>
          </p>
        )}
        <button type="button" data-testid="setup-review" onClick={onReview}
          className="mt-3 inline-flex items-center gap-1.5 rounded-(--radius-control) bg-primary px-4 py-2 text-[13px] font-semibold text-white transition-opacity hover:opacity-90">
          Check the plan <ChevronRight aria-hidden className="size-3.5" />
        </button>
      </section>

      <aside className="space-y-3 text-[12px] leading-relaxed text-ink-soft">
        <div className="rounded-(--radius-card) border border-hairline bg-surface p-3.5">
          <h2 className="mb-1 text-[12.5px] font-medium text-ink">The shape</h2>
          <p>
            A top-level <span className="font-data">organizations:</span> list. Each may carry{" "}
            <span className="font-data">max_budget</span> and a list of{" "}
            <span className="font-data">apps</span>; each app may carry{" "}
            <span className="font-data">users</span> (by email) and{" "}
            <span className="font-data">keys</span>. Give a person{" "}
            <span className="font-data">key: true</span> for a plain key, or a mapping to set its
            label, budget or rate limits. YAML or JSON both work.
          </p>
        </div>

        <div className="rounded-(--radius-card) border border-hairline bg-surface p-3.5">
          <h2 className="mb-1 text-[12.5px] font-medium text-ink">Keys are service keys</h2>
          <p>
            Never personal ones. A personal key's owner is the account that issued it, and the key
            goes inactive if that account is ever disabled - so issuing personal keys on a
            customer's behalf would tie their access to whoever ran this import. A service key
            carries no owner and is still attributed to the person.
          </p>
        </div>

        <div className="rounded-(--radius-card) border border-warn/40 bg-warn/[0.07] p-3.5 text-[#7a5a14]">
          <h2 className="mb-1 flex items-center gap-1.5 text-[12.5px] font-medium">
            <TriangleAlert aria-hidden className="size-3.5" /> This is not all-or-nothing
          </h2>
          <p>
            There is no bulk endpoint behind these creates, so this runs as one call per line of the
            plan. A failure partway through leaves everything before it standing. The next step
            reports every node, and re-running reuses an organization that already exists rather
            than duplicating it.
          </p>
        </div>

        {orgsUnavailable && (
          <div className="rounded-(--radius-card) border border-hairline bg-surface p-3.5">
            <p>
              The organization list could not be read, so the plan cannot tell you which of these
              already exist. It will still run; a name that is taken will fail at that node.
            </p>
          </div>
        )}
      </aside>
    </div>
  );
}

/* ── step 2 ─────────────────────────────────────────────────────────────── */

function Review({ plan, running, results, onBack, onApply }: {
  plan: SetupPlan; running: boolean; results: SetupResult[];
  onBack: () => void; onApply: () => void;
}) {
  const done = new Map(results.map((r) => [r.node.id, r]));
  return (
    <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
      <header className="mb-3 flex flex-wrap items-baseline gap-x-4 gap-y-1">
        <span data-testid="setup-counts" className="text-[13px] text-ink">
          <b className="font-semibold">{plan.creates}</b> to create
          {plan.skips > 0 && <>, <b className="font-semibold">{plan.skips}</b> already there</>}
          {plan.invalid > 0 && (
            <>, <b className="font-semibold text-[#9a6516]">{plan.invalid}</b> unusable</>
          )}
        </span>
        {plan.invalid > 0 && (
          <span className="text-[12px] text-ink-faint">
            Unusable rows are skipped; everything else still runs.
          </span>
        )}
      </header>

      <div className="rounded-(--radius-control) border border-hairline">
        <LocalReview rows={plan.nodes} label="organization setup rows" describe={n=>({id:n.id,text:n.name,entity:n.kind,operation:n.status,blocking:n.status==="invalid"})}>{n=>{
          const r = done.get(n.id);
          return (
            <div key={n.id} data-testid={`plan-node-${n.id}`}
              className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5 border-b border-hairline px-3 py-1.5 text-[12px] last:border-b-0">
              <span style={{ paddingLeft: `${n.depth * 18}px` }} className="font-data text-ink">
                {n.name}
              </span>
              <span className="text-[11px] text-ink-faint">{KIND_LABEL[n.kind]}</span>
              {n.status === "exists" && (
                <span className="rounded-full bg-surface px-1.5 py-0.5 text-[10px] text-ink-soft">
                  already there
                </span>
              )}
              {n.status === "invalid" && (
                <span className="rounded-full bg-warn/12 px-1.5 py-0.5 text-[10px] font-medium text-[#9a6516]">
                  {n.problem}
                </span>
              )}
              {r && (
                <span className={cn("ml-auto text-[11px]",
                  r.ok ? "text-[#0c7a5c]" : "text-danger")}>
                  {r.ok ? (r.skipped ? "reused" : "created") : r.error}
                </span>
              )}
            </div>
          );
        }}</LocalReview>
      </div>

      <div className="mt-3 flex flex-wrap items-center gap-2">
        <button type="button" onClick={onBack} disabled={running}
          className="rounded-(--radius-control) border border-hairline bg-ground px-3 py-1.5 text-[12.5px] text-ink-soft transition-colors hover:bg-surface hover:text-ink disabled:opacity-40">
          Back
        </button>
        <button type="button" data-testid="setup-apply" onClick={onApply}
          disabled={running || plan.creates === 0}
          className="rounded-(--radius-control) bg-primary px-4 py-2 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
          {running ? `Creating... (${results.length}/${plan.nodes.length})`
            : `Create ${plan.creates} thing${plan.creates === 1 ? "" : "s"}`}
        </button>
        <span className="text-[11.5px] text-ink-faint">
          Runs one call at a time. It cannot be undone in one step.
        </span>
      </div>
    </section>
  );
}

/* ── step 3 ─────────────────────────────────────────────────────────────── */

function Done({ results, onAgain }: { results: SetupResult[]; onAgain: () => void }) {
  const created = results.filter((r) => r.ok && !r.skipped).length;
  const failed = results.filter((r) => !r.ok && !r.skipped);
  const handover = asHandoverText(results);
  const [copied, setCopied] = useState(false);

  return (
    <div className="space-y-4">
      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
        <h2 className="text-[15px] font-semibold text-ink" data-testid="setup-summary">
          {created} created
          {failed.length > 0 && <span className="text-danger">, {failed.length} failed</span>}
        </h2>
        {failed.length > 0 && (
          <ul className="mt-2 space-y-1 text-[12px] text-ink-soft">
            {failed.map((r) => (
              <li key={r.node.id}>
                <span className="font-data text-ink">{r.node.name}</span>{" "}
                <span className="text-danger">{r.error}</span>
              </li>
            ))}
          </ul>
        )}
        {failed.length > 0 && (
          <p className="mt-2 max-w-[72ch] text-[12px] leading-relaxed text-ink-soft">
            Everything that succeeded is already live. Fix the document and run it again - the
            organizations and anything else already standing will be reused rather than duplicated.
          </p>
        )}
      </section>

      {handover && (
        <section className="rounded-(--radius-card) border border-hairline bg-ground p-4">
          <div className="mb-1.5 flex flex-wrap items-center justify-between gap-2">
            <h2 className="text-[13px] font-medium text-ink">The keys, once</h2>
            <button type="button" data-testid="setup-copy"
              onClick={() => { void navigator.clipboard?.writeText(handover); setCopied(true); }}
              className="inline-flex items-center gap-1.5 rounded-(--radius-control) border border-hairline px-2.5 py-1 text-[12px] text-ink-soft transition-colors hover:bg-surface hover:text-ink">
              <Copy aria-hidden className="size-3.5" /> {copied ? "Copied" : "Copy"}
            </button>
          </div>
          <p className="mb-2 max-w-[72ch] text-[12px] leading-relaxed text-[#7a5a14]">
            These are shown once and cannot be retrieved afterwards. Copy them somewhere safe before
            leaving this page.
          </p>
          <pre className="overflow-x-auto rounded-(--radius-control) bg-surface px-3 py-2.5 font-data text-[11.5px] leading-relaxed text-ink">
            {handover}
          </pre>
        </section>
      )}

      <button type="button" onClick={onAgain}
        className="rounded-(--radius-control) border border-hairline bg-ground px-3 py-1.5 text-[12.5px] text-ink-soft transition-colors hover:bg-surface hover:text-ink">
        Set up another
      </button>
    </div>
  );
}
