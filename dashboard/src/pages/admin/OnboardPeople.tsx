import { LocalReview } from "@/components/workspace/LocalReview";
import { ScopeBrowser } from "@/components/workspace/ScopeBrowser";
import { OrganizationPicker } from "@/components/workspace/OrganizationPicker";
import { accountNames, organizationNames } from "@/lib/identityLookup";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle, BookOpen, Check, Copy, KeyRound, TriangleAlert, UserPlus, Wand2, X,
} from "lucide-react";
import { ApiError } from "@/lib/api";
import { cn } from "@/lib/utils";
import { orgs as orgsApi } from "@/lib/orgs";
import { scopes, type GrantRole } from "@/lib/scopes";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import {
  ACCOUNT_ROLES, derivesNothingReason, exampleRoster, generatePassword,
  onboarding, outcomeSentence, parseRoster, planOnboarding,
  type AccountRole, type AppliedRow, type DraftPerson,
} from "@/lib/onboarding";

/**
 * Admin > Onboard people.
 *
 * <p>Bringing people into the gateway was previously a matter of knowing that an "account" and a
 * "user" are different things, that a role silently derives a grant for three shapes and nothing
 * for the rest, and that the scope tree only accepts principals - which only accounts become. All
 * of that is real, none of it was written down anywhere a person doing the onboarding would look,
 * and there was no way to do more than one person at a time.
 *
 * <h2>Three honesty rules this page is built around</h2>
 *
 * <p><b>It is not atomic, and it must not borrow the registry import's language.</b> That import is
 * all-or-nothing because the server plans and applies it in one transaction. There is no bulk
 * endpoint for accounts, so this is N sequential calls from the browser: a failure at row seven
 * leaves the first six created. The page says so before you apply and reports per row after.
 *
 * <p><b>The silent shape is predicted, not discovered.</b> {@code CoreProjector.projectAccount}
 * derives a grant for exactly three combinations and skips the others - an admin attached to one
 * organisation is the common trap, and it produces a person who can sign in and see nothing. The
 * plan flags that per row, before anything is created.
 *
 * <p><b>Passwords are shown once and the page never keeps them.</b> There is no invite flow, no
 * reset token and no force-change flag in the gateway, so a generated password is all there is.
 * It is minted with crypto.getRandomValues, held in component state for the length of the reveal,
 * and gone on navigation - which the copy says plainly rather than implying a safety net.
 */

type Step = "compose" | "review" | "done";

export default function OnboardPeople() {
  const qc = useQueryClient();
  const [step, setStep] = useState<Step>("compose");
  const [text, setText] = useState("");
  const [role, setRole] = useState<AccountRole>("VIEWER");
  const [chosenOrg, setChosenOrg] = useState<string | null>(null);
  const [scopeId, setScopeId] = useState("");
  const [scopeRole, setScopeRole] = useState<GrantRole>("VIEWER");
  const [people, setPeople] = useState<DraftPerson[]>([]);
  const [results, setResults] = useState<AppliedRow[]>([]);
  const [running, setRunning] = useState(false);

  const orgsQ = useQuery({ queryKey: ["orgs-first"], queryFn: orgsApi.first });
  const [resolvedOrgs, setResolvedOrgs] = useState<{ id: string; name: string }[]>([]);
  const [scopeNode, setScopeNode] = useState<{ id: string; name: string; kind: string } | null>(null);
  const [knownAccounts, setKnownAccounts] = useState<{ id: string; username: string }[]>([]);
  const [reviewError, setReviewError] = useState("");
  const orgList = useMemo(() => [...new Map([...(orgsQ.data ?? []), ...resolvedOrgs].map(o => [o.id, o])).values()], [orgsQ.data, resolvedOrgs]);
  // The first organisation stands in until they choose. The old default - viewer with no
  // organisation - is one of the shapes that derives NO access, so the page opened on a warning
  // the reader had not caused and could not interpret. Derived rather than synced into state:
  // null means "has not chosen", "" means "deliberately none".
  const orgId = chosenOrg ?? orgList[0]?.id ?? "";
  const scopeList = useMemo(() => scopeNode ? [{ node: scopeNode, path: scopeNode.name }] : [], [scopeNode]);
  const scopeName = (id: string) =>
    scopeList.find((s) => s.node.id === id)?.node.name ?? null;

  const plan = useMemo(
    () => planOnboarding(people, knownAccounts as import("@/lib/accounts").Account[], scopeName),
    // eslint-disable-next-line react-hooks/exhaustive-deps -- scopeName reads scopeList
    [people, knownAccounts, scopeList]);

  async function review() {
    setReviewError("");
    try {
      const names = text.split("\n").map(line => line.split(/[,\t]/)[2]?.trim()).filter((n): n is string => !!n);
      const found = await organizationNames(names);
      const unambiguous = found.filter(o => found.filter(x => x.name.toLowerCase() === o.name.toLowerCase()).length === 1);
      const requested = new Set(names.map(n => n.toLowerCase()));
      const all = [...orgList.filter(o => !requested.has(o.name.toLowerCase())), ...unambiguous];
      const parsed = parseRoster(text, { role, orgId, scopeId, scopeRole }, all);
      const accounts = await accountNames(parsed.map(p => p.username));
      setKnownAccounts(accounts); setResolvedOrgs(unambiguous); setPeople(parsed); setStep("review");
    } catch (e) { setReviewError(e instanceof Error ? e.message : "Could not verify the complete roster"); }
  }

  /**
   * Applies the plan one person at a time.
   *
   * <p>Sequential on purpose: there is no bulk endpoint, and firing N creates in parallel would
   * make the failure report unorderable and hammer a control plane that has no reason to expect
   * it. A grant failure after a successful create is reported as PARTIAL rather than as a failure,
   * because the account exists and re-running the row would collide on the username.
   */
  async function apply() {
    setRunning(true);
    const out: AppliedRow[] = [];
    for (const row of plan.rows) {
      if (row.status !== "create") continue;
      const p = row.person;
      const password = generatePassword();
      try {
        const created = await onboarding.createAccount(
          p.username.trim(), password, p.role, p.orgId || null);
        let granted = false;
        let partial = false;
        let error: string | undefined;
        if (p.scopeId) {
          try {
            await scopes.grant(p.scopeId, created.id, p.scopeRole);
            granted = true;
          } catch (e) {
            partial = true;
            error = e instanceof ApiError ? e.message : "the grant failed";
          }
        }
        out.push({ key: p.key, username: p.username, ok: true, password, granted, partial, error });
      } catch (e) {
        out.push({ key: p.key, username: p.username, ok: false,
          error: e instanceof ApiError ? e.message : "could not create this account" });
      }
      setResults([...out]);
    }
    setRunning(false);
    setStep("done");
    qc.invalidateQueries({ queryKey: ["accounts"] });
  }

  return (
    <div className="mx-auto max-w-[1080px]">
      <header className="mb-4">
        <PageTitle page="onboard" className="text-[23px] font-semibold tracking-tight text-ink">Onboard people</PageTitle>
        <p className="mt-1 max-w-[72ch] text-[13.5px] text-ink-soft">
          Create sign-ins for a group of people and put each of them somewhere in your scope tree,
          in one pass.
        </p>
      </header>

      <Rail step={step} />
      {reviewError && <p role="alert">{reviewError}</p>}

      {step === "compose" && (
        <Compose
          text={text} setText={setText}
          role={role} setRole={setRole}
          orgId={orgId} setOrgId={setChosenOrg}
          scopeId={scopeId} setScopeId={setScopeId}
          scopeRole={scopeRole} setScopeRole={setScopeRole}
          orgList={orgList} scopeList={scopeList}
          onReview={review}
          scopeName={scopeName}
          accountsUnavailable={!!reviewError} onScopeNode={setScopeNode}
        />
      )}

      {step === "review" && (
        <Review plan={plan} running={running} onBack={() => setStep("compose")} onApply={apply}
          orgName={(id) => orgList.find((o) => o.id === id)?.name ?? null} />
      )}

      {step === "done" && <Done results={results} onAgain={() => {
        setStep("compose"); setText(""); setPeople([]); setResults([]);
      }} />}
    </div>
  );
}

function Rail({ step }: { step: Step }) {
  const steps: [Step, string][] = [
    ["compose", "Who is joining"], ["review", "Check the plan"], ["done", "Hand out sign-ins"],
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

function Compose({ text, setText, role, setRole, orgId, setOrgId, scopeId, setScopeId,
                   scopeRole, setScopeRole, orgList, onReview, scopeName,
                   accountsUnavailable, onScopeNode }: {
  text: string; setText: (v: string) => void;
  role: AccountRole; setRole: (v: AccountRole) => void;
  orgId: string; setOrgId: (v: string) => void;
  scopeId: string; setScopeId: (v: string) => void;
  scopeRole: GrantRole; setScopeRole: (v: GrantRole) => void;
  orgList: { id: string; name: string }[];
  scopeList: { node: { id: string; name: string; kind: string }; path: string }[];
  onReview: () => void;
  scopeName: (id: string) => string | null;
  accountsUnavailable: boolean;
  onScopeNode: (node: { id: string; name: string; kind: string }) => void;
}) {
  const nothingDerived = derivesNothingReason(role, !!orgId);
  const orgName = orgList.find((o) => o.id === orgId)?.name ?? null;
  const example = exampleRoster(orgList);
  const firstName = (text.split("\n")[0] ?? "").split(",")[0].trim() || "Someone you add";
  return (
    <div className="space-y-4">
      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div>
            <h2 className="text-[13px] font-semibold text-ink">Who is joining</h2>
            <p className="mt-0.5 max-w-[68ch] text-[11.5px] leading-relaxed text-ink-soft">
              One sign-in name per line - whatever they will type to log in. A name on its own uses
              the defaults below; to vary someone, add their role and organisation after commas.
            </p>
          </div>
          <button type="button" data-testid="onboard-example"
            onClick={() => setText(example)}
            className="flex flex-none items-center gap-1.5 rounded-(--radius-control) border border-hairline px-2.5 py-1.5 text-[12px] font-medium text-primary-deep transition-colors hover:bg-primary-wash">
            <Wand2 aria-hidden className="size-3.5" /> Fill in an example
          </button>
        </div>

        {/* The format, shown as a worked line rather than described. */}
        <div className="mt-2 rounded-(--radius-control) bg-surface px-3 py-2">
          <p className="font-data text-[11.5px] text-ink">
            {orgList[0]
              ? `srinivas.lead,  TENANT_ADMIN,  ${orgList[0].name}`
              : "srinivas.lead,  TENANT_ADMIN"}
          </p>
          <p className="mt-1 flex flex-wrap gap-x-4 text-[10.5px] text-ink-faint">
            <span>the sign-in name</span>
            <span>what they can do</span>
            {orgList[0] && <span>which organisation</span>}
          </p>
        </div>
        <textarea
          value={text} onChange={(e) => setText(e.target.value)} spellCheck={false}
          aria-label="People to onboard"
          placeholder={example}
          className="mt-2.5 h-40 w-full resize-y rounded-(--radius-control) border border-hairline bg-ground p-3 font-data text-[12.5px] leading-relaxed text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
        {accountsUnavailable && (
          <p className="mt-2 flex items-start gap-1.5 text-[11.5px] leading-relaxed text-[#8a6417]">
            <TriangleAlert aria-hidden className="mt-0.5 size-3 flex-none" />
            <span>
              Existing accounts could not be listed, so this cannot warn you about names that are
              already taken. Those rows will fail at the last moment instead.
            </span>
          </p>
        )}
      </section>

      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
        <h2 className="text-[13px] font-semibold text-ink">What they get by default</h2>
        <div className="mt-2.5 grid gap-3 sm:grid-cols-2">
          <label className="block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">Sign-in role</span>
            <select value={role} onChange={(e) => setRole(e.target.value as AccountRole)}
              className="w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[13px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
              {ACCOUNT_ROLES.map((r) => <option key={r} value={r}>{r.toLowerCase().replace("_", " ")}</option>)}
            </select>
          </label>
          <div className="block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">Organisation</span>
            <OrganizationPicker label="Organisation" value={orgId} onChange={setOrgId} empty="none - platform staff" />
          </div>
        </div>

        <p data-testid="onboard-outcome"
          className="mt-2.5 rounded-(--radius-control) border border-hairline bg-surface px-3 py-2 text-[12.5px] leading-relaxed text-ink-soft">
          <b className="font-data font-medium text-ink">{firstName}</b>{" "}
          {outcomeSentence(role, orgName, scopeId ? scopeName(scopeId) : null, scopeRole)}.
        </p>

        {/* The trap, caught while it is still a choice rather than after 40 accounts exist. */}
        {nothingDerived && (
          <p data-testid="onboard-derives-nothing"
            className="mt-2.5 flex items-start gap-1.5 rounded-(--radius-control) bg-warn/10 px-2.5 py-2 text-[11.5px] leading-relaxed text-[#7a5a14]">
            <AlertTriangle aria-hidden className="mt-0.5 size-3.5 flex-none" />
            <span>
              This combination gives nobody any access: {nothingDerived}. Choose a level below so
              they get one explicitly, or change the role.
            </span>
          </p>
        )}

        <div className="mt-3 grid gap-3 sm:grid-cols-2">
          <div className="block">
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
              Also place them at
            </span>
            <button type="button" className="text-xs text-primary-deep" onClick={() => setScopeId("")}>Clear placement</button>
            <ScopeBrowser value={scopeId} onSelect={node => { onScopeNode(node); setScopeId(node.id); }} />
          </div>
          <label className={cn("block", !scopeId && "opacity-50")}>
            <span className="mb-1 block text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">as</span>
            <select value={scopeRole} disabled={!scopeId}
              onChange={(e) => setScopeRole(e.target.value as GrantRole)}
              className="w-full rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 text-[13px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40">
              {(["OWNER", "ADMIN", "DEVELOPER", "VIEWER"] as GrantRole[]).map((r) => (
                <option key={r} value={r}>{r.toLowerCase()}</option>
              ))}
            </select>
          </label>
        </div>
      </section>

      <div className="flex items-center gap-2 text-[12px] text-ink-faint">
        <BookOpen aria-hidden className="size-3.5" />
        <span>
          The full picture, including what this cannot do, is in{" "}
          <span className="font-data text-ink-soft">docs/ui-onboarding.md</span>.
        </span>
      </div>

      <ReadingGuide summary="What does onboarding someone actually create? Read this first">
        <Term label="A sign-in, not an API user.">
          This makes someone an account that can log into this dashboard and be given access in the
          scope tree. It does NOT create the email-only identities that hold API keys - those live
          under an app, on the Organizations pages, and the gateway keeps the two apart on purpose.
        </Term>
        <Term label="The sign-in role hands out access by itself, for three combinations only.">
          An admin with no organisation becomes owner of the whole platform. A tenant admin, or a
          viewer, with an organisation gets that role over it. Anything else - notably an admin
          attached to one organisation - creates the person but gives them nothing, so they can sign
          in and see an empty dashboard. The plan flags that before you apply.
        </Term>
        <Term label="Placing them is how you get anything more specific.">
          A grant at a level reaches that level and everything under it. Pick the narrowest one that
          still covers their work.
        </Term>
        <Term label="Passwords are shown once.">
          There is no invitation email and no password reset in the gateway yet, so this page makes a
          strong password for each person and shows it at the end. Copy them before you leave the
          page - they are not stored anywhere and cannot be shown again.
        </Term>
      </ReadingGuide>

      <div className="flex justify-end">
        <button type="button" onClick={onReview} disabled={!text.trim()}
          className="rounded-(--radius-control) bg-primary px-4 py-2 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
          Check the plan
        </button>
      </div>
    </div>
  );
}

/* ── step 2 ─────────────────────────────────────────────────────────────── */

function Review({ plan, running, onBack, onApply, orgName }: {
  plan: ReturnType<typeof planOnboarding>; running: boolean;
  onBack: () => void; onApply: () => void; orgName: (id: string) => string | null;
}) {
  return (
    <div className="space-y-4">
      <section className="overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
        <header className="flex flex-wrap items-baseline justify-between gap-2 border-b border-hairline px-4 py-3">
          <h2 className="text-[13px] font-semibold text-ink">
            {plan.creates} to create{plan.problems > 0 && `, ${plan.problems} that cannot be`}
          </h2>
          <span className="text-[11.5px] text-ink-faint">Nothing has been created yet.</span>
        </header>

        <div className="divide-y divide-hairline">
          <LocalReview rows={plan.rows} label="onboarding rows" describe={row=>({id:row.key,text:row.person.username,operation:row.status,blocking:row.status==="invalid"})}>{row=>(
            <div key={row.key} data-testid={`plan-row-${row.person.username}`}
              className="flex items-start gap-3 px-4 py-2.5">
              <span aria-hidden className={cn("mt-0.5 flex size-5 flex-none items-center justify-center rounded-full",
                row.status === "create" ? "bg-ok/15 text-[#0c7a5c]" : "bg-danger/12 text-danger")}>
                {row.status === "create" ? <Check className="size-3" /> : <X className="size-3" />}
              </span>
              <div className="min-w-0 flex-1">
                <p className="text-[13px] font-medium text-ink">
                  {row.person.username}
                  <span className="ml-2 font-normal text-[11.5px] text-ink-soft">
                    {row.person.role.toLowerCase().replace("_", " ")}
                    {row.person.orgId && !row.person.orgId.startsWith("?")
                      && ` at ${orgName(row.person.orgId) ?? "an organisation"}`}
                  </span>
                </p>
                {row.problem && (
                  <p className="mt-0.5 text-[11.5px] leading-relaxed text-danger">{row.problem}</p>
                )}
                {row.status === "create" && (
                  <ul className="mt-0.5 space-y-0.5">
                    {row.derived && (
                      <li className="text-[11.5px] text-ink-soft">becomes {row.derived}</li>
                    )}
                    {row.derivesNothing && !row.explicit && (
                      <li className="text-[11.5px] leading-relaxed text-[#8a6417]">
                        gets no access at all - {derivesNothingReason(row.person.role, !!row.person.orgId)}
                      </li>
                    )}
                    {row.explicit && (
                      <li className="text-[11.5px] text-ink-soft">and becomes {row.explicit}</li>
                    )}
                  </ul>
                )}
              </div>
            </div>
          )}</LocalReview>
        </div>
      </section>

      {/* The registry import is atomic. This is not, and the difference has to be said out loud. */}
      <p data-testid="onboard-not-atomic"
        className="flex items-start gap-2 rounded-(--radius-card) border border-warn/45 bg-warn/[0.07] px-4 py-3 text-[12.5px] leading-relaxed text-[#7a5a14]">
        <AlertTriangle aria-hidden className="mt-0.5 size-4 flex-none" />
        <span>
          <b className="font-semibold">These are created one at a time, and it cannot be undone as a
          batch.</b> If one fails partway through, the people before it are already created. You will
          get a result for every row, and you can safely re-run the ones that failed - a name that
          already exists is refused rather than duplicated.
        </span>
      </p>

      <div className="flex flex-wrap justify-end gap-2">
        <button type="button" onClick={onBack} disabled={running}
          className="rounded-(--radius-control) border border-hairline px-4 py-2 text-[13px] font-medium text-ink-soft transition-colors hover:text-ink disabled:opacity-40">
          Back
        </button>
        <button type="button" onClick={onApply} disabled={running || plan.creates === 0}
          className="rounded-(--radius-control) bg-primary px-4 py-2 text-[13px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
          {running ? "Creating..." : `Create ${plan.creates} sign-in${plan.creates === 1 ? "" : "s"}`}
        </button>
      </div>
    </div>
  );
}

/* ── step 3 ─────────────────────────────────────────────────────────────── */

function Done({ results, onAgain }: { results: AppliedRow[]; onAgain: () => void }) {
  const ok = results.filter((r) => r.ok);
  const failed = results.filter((r) => !r.ok);
  const [copied, setCopied] = useState<string | null>(null);

  const copy = async (username: string, password: string) => {
    try {
      await navigator.clipboard.writeText(`${username}  ${password}`);
      setCopied(username);
      setTimeout(() => setCopied(null), 1800);
    } catch {
      setCopied(null);   // clipboard can be refused; the value is on screen either way
    }
  };

  return (
    <div className="space-y-4">
      <section className="rounded-(--radius-card) border border-hairline bg-ground p-4 shadow-(--shadow-card)">
        <h2 className="flex items-center gap-2 text-[13px] font-semibold text-ink">
          <KeyRound aria-hidden className="size-4 text-primary-deep" />
          {ok.length} sign-in{ok.length === 1 ? "" : "s"} created
        </h2>
        <p data-testid="onboard-once" className="mt-1 max-w-[68ch] text-[12px] leading-relaxed text-[#7a5a14]">
          <b className="font-semibold">These passwords are shown once.</b> They are not stored
          anywhere and cannot be shown again - copy them now and hand them over however you normally
          share a secret. Nothing forces anyone to change theirs afterwards, so treat these as the
          real password rather than a temporary one.
        </p>

        <div className="mt-3 space-y-1">
          <LocalReview rows={ok} label="created sign-ins" describe={r=>({id:r.key,text:r.username})}>{r => (
            <div key={r.key} data-testid={`result-${r.username}`}
              className="flex flex-wrap items-center gap-2 rounded-(--radius-control) bg-surface px-2.5 py-2">
              <span className="w-40 flex-none truncate text-[12.5px] font-medium text-ink">{r.username}</span>
              <code className="min-w-0 flex-1 truncate font-data text-[12px] text-ink">{r.password}</code>
              {r.partial && (
                <span title={r.error}
                  className="rounded-full bg-warn/15 px-2 py-0.5 text-[10.5px] font-medium text-[#7a5a14]">
                  created, but not placed
                </span>
              )}
              {r.granted && (
                <span className="rounded-full bg-ok/12 px-2 py-0.5 text-[10.5px] font-medium text-[#0c7a5c]">
                  placed
                </span>
              )}
              <button type="button" onClick={() => copy(r.username, r.password!)}
                aria-label={`Copy the sign-in for ${r.username}`}
                className="flex-none rounded p-1 text-ink-faint transition-colors hover:bg-primary-wash hover:text-primary-deep">
                {copied === r.username ? <Check className="size-3.5" /> : <Copy className="size-3.5" />}
              </button>
            </div>
          )}</LocalReview>
        </div>
      </section>

      {failed.length > 0 && (
        <section className="rounded-(--radius-card) border border-danger/35 bg-danger/[0.05] p-4">
          <h2 className="text-[13px] font-semibold text-danger">
            {failed.length} could not be created
          </h2>
          <p className="mt-0.5 text-[11.5px] text-ink-soft">
            Everyone above was created before these failed. Fix the names and run those rows again.
          </p>
          <div className="mt-2 space-y-1">
            {failed.map((r) => (
              <p key={r.key} className="text-[12px] text-ink">
                <span className="font-medium">{r.username}</span>
                <span className="text-ink-soft"> - {r.error}</span>
              </p>
            ))}
          </div>
        </section>
      )}

      <div className="flex justify-end">
        <button type="button" onClick={onAgain}
          className="flex items-center gap-1.5 rounded-(--radius-control) border border-hairline px-4 py-2 text-[13px] font-medium text-ink-soft transition-colors hover:text-ink">
          <UserPlus className="size-3.5" /> Onboard more people
        </button>
      </div>
    </div>
  );
}
