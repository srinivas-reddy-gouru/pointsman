import { useQuery } from "@tanstack/react-query";
import { userEmails } from "@/lib/identityLookup";
import { useDebouncedValue } from "@/lib/useDebouncedValue";
import { LocalReview } from "@/components/workspace/LocalReview";
import { useMemo, useState } from "react";
import { AlertTriangle, Check, Copy, X } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { cn } from "@/lib/utils";
import type { UserRow } from "@/lib/hierarchy";
import {
  applyTeam, asHandoverText, parseEmails, planTeam, type TeamResult,
} from "@/lib/teamOnboarding";

/**
 * Add a whole team at once, and optionally issue each person a key in the same pass.
 *
 * <p><b>Why this and not the account importer.</b> Creating a console account is OWNER-at-root and
 * cannot be delegated, so the operator is a bottleneck for every one of them. Creating a hierarchy
 * user and issuing its key are {@code requireManage} and {@code requireCreate} - a team's own
 * workspace admin can do both. So the path that actually carries volume at a large customer is
 * this one, on the team's own page, with no operator and no password involved.
 *
 * <p><b>The once-only reveal is the whole reason this is a three-step dialog.</b> A raw key comes
 * back exactly once and is unrecoverable afterwards. Issuing twenty of them behind a spinner that
 * then closes would destroy twenty secrets. So the reveal is a step of its own, it cannot be
 * reached by accident, and there is a copy-all for the realistic case of pasting them into
 * whatever the team uses to share secrets.
 *
 * <p><b>It is not atomic.</b> No bulk endpoint exists; this is N sequential calls. A failure at
 * row seven leaves six people added, and the dialog says so before you start rather than borrowing
 * the registry import's all-or-nothing language.
 */
export function AddTeamDialog({ open, onOpenChange, appId, appName, onDone }: {
  open: boolean;
  onOpenChange: (o: boolean) => void;
  appId: string;
  appName: string;
  /** The team as it stands, so an address already present is caught before it is sent. */
  existing: UserRow[];
  onDone: () => void;
}) {
  const [text, setText] = useState("");
  const [issueKeys, setIssueKeys] = useState(true);
  const [phase, setPhase] = useState<"compose" | "running" | "done">("compose");
  const [results, setResults] = useState<TeamResult[]>([]);
  const [copiedAll, setCopiedAll] = useState(false);

  const checked=useDebouncedValue(text);
  const drafts=useMemo(()=>parseEmails(checked),[checked]);
  const lookup=useQuery({queryKey:["team-user-lookup",appId,checked],queryFn:()=>userEmails(appId,drafts.map(d=>d.email)),enabled:open&&drafts.length>0,retry:false});
  const plan=useMemo(()=>planTeam(drafts,lookup.data??[]),[drafts,lookup.data]);
  const verified=checked===text&&lookup.isSuccess&&!lookup.isError;
  const issued = results.filter((r) => r.ok && r.issued);
  const failed = results.filter((r) => !r.ok);

  function reset() {
    setText(""); setResults([]); setPhase("compose"); setCopiedAll(false);
  }

  async function run() {
    if(!verified) return;
    setPhase("running");
    const out = await applyTeam(appId, plan, { issueKeys }, setResults);
    setResults(out);
    setPhase("done");
    onDone();
  }

  /** Closing after a reveal destroys the only copy of those keys, so it is confirmed. */
  function requestClose(next: boolean) {
    if (!next && phase === "done" && issued.length > 0 && !copiedAll) {
      const sure = window.confirm(
        `${issued.length} key${issued.length === 1 ? " has" : "s have"} not been copied yet. `
        + "They cannot be shown again. Close anyway?");
      if (!sure) return;
    }
    onOpenChange(next);
    if (!next) reset();
  }

  return (
    <Dialog open={open} onOpenChange={requestClose}>
      <DialogContent className="max-w-2xl">
        <DialogHeader>
          <DialogTitle>
            {phase === "done" ? `Added to ${appName}` : `Add people to ${appName}`}
          </DialogTitle>
        </DialogHeader>

        {phase !== "done" && (
          <div className="mt-2 space-y-3">
            <p className="text-[12.5px] leading-relaxed text-ink-soft">
              Paste their email addresses - one per line, or separated by commas. A line like
              <span className="font-data"> Srinivas Reddy &lt;srinivas@acme.com&gt;</span> works too, so you
              can paste straight out of a mail client.
            </p>
            <textarea
              value={text} onChange={(e) => setText(e.target.value)} spellCheck={false}
              disabled={phase === "running"} aria-label="Email addresses"
              placeholder={"srinivas@acme.com\nsrinivas.lead@acme.com\nsrinivas.audit@acme.com"}
              className="h-36 w-full resize-y rounded-(--radius-control) border border-hairline bg-ground p-3 font-data text-[12.5px] leading-relaxed text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40 disabled:opacity-60" />

            <label className="flex items-start gap-2 text-[12.5px] text-ink-soft">
              <input type="checkbox" checked={issueKeys} disabled={phase === "running"}
                onChange={(e) => setIssueKeys(e.target.checked)} className="mt-0.5" />
              <span>
                Also give each of them an API key
                <span className="block text-[11.5px] text-ink-faint">
                  Shown once, on the next screen. Without this they exist on the team but cannot
                  call anything until someone issues them a key.
                </span>
                <span className="mt-1 block text-[11.5px] text-ink-faint">
                  These are issued as <b className="font-medium text-ink-soft">service</b> keys, not
                  personal ones. A personal key belongs to the account that issued it and stops
                  working if that account is ever disabled - which would tie this whole team's
                  access to you.
                </span>
              </span>
            </label>

            {plan.rows.length > 0 && (
              <div data-testid="team-plan" className="max-h-40 overflow-auto rounded-(--radius-control) border border-hairline">
                <LocalReview rows={plan.rows} label="team members to add" describe={r=>({id:r.key,text:r.email,operation:r.status,blocking:r.status==="invalid"})}>{r=>(
                  <div key={r.key}
                    className="flex items-center gap-2 border-b border-hairline px-2.5 py-1.5 last:border-b-0">
                    <span aria-hidden className={cn("flex size-4 flex-none items-center justify-center rounded-full",
                      r.status === "create" ? "bg-ok/15 text-[#0c7a5c]" : "bg-ink-faint/15 text-ink-faint")}>
                      {r.status === "create" ? <Check className="size-2.5" /> : <X className="size-2.5" />}
                    </span>
                    <span className="min-w-0 flex-1 truncate font-data text-[12px] text-ink">{r.email}</span>
                    {r.problem && <span className="flex-none text-[11.5px] text-ink-faint">{r.problem}</span>}
                  </div>
                )}</LocalReview>
              </div>
            )}

            {plan.creates > 0 && (
              <p data-testid="team-not-atomic"
                className="flex items-start gap-1.5 rounded-(--radius-control) bg-warn/10 px-2.5 py-2 text-[11.5px] leading-relaxed text-[#7a5a14]">
                <AlertTriangle aria-hidden className="mt-0.5 size-3.5 flex-none" />
                <span>
                  These are added one at a time. If one fails partway through, the people before it
                  are already added - you will get a result for each.
                </span>
              </p>
            )}

            <div className="flex items-center justify-between gap-2">
              <span className="text-[12px] text-ink-faint">
                {plan.creates > 0
                  ? `${plan.creates} to add${plan.problems ? `, ${plan.problems} skipped` : ""}`
                  : plan.problems > 0 ? `nothing to add - ${plan.problems} skipped` : ""}
                {phase === "running" && ` - ${results.length} done`}
              </span>
              <div className="flex gap-2">
                <Button type="button" variant="ghost" disabled={phase === "running"}
                  onClick={() => requestClose(false)}>Cancel</Button>
                {lookup.isFetching&&<p role="status" className="text-xs">Checking the complete roster against this workspace...</p>}
                {lookup.isError&&<p role="alert" className="text-xs text-danger">Could not verify existing members. Edit the list or reopen to retry.</p>}
                <Button type="button" onClick={run} disabled={!verified || plan.creates === 0 || phase === "running"}>
                  {phase === "running"
                    ? `Adding ${results.length + 1} of ${plan.creates}...`
                    : `Add ${plan.creates}${issueKeys ? " and issue keys" : ""}`}
                </Button>
              </div>
            </div>
          </div>
        )}

        {phase === "done" && (
          <div className="mt-2 space-y-3">
            {issued.length > 0 && (
              <>
                <p data-testid="team-once"
                  className="rounded-(--radius-control) border border-warn/45 bg-warn/[0.07] px-3 py-2 text-[12px] leading-relaxed text-[#7a5a14]">
                  <b className="font-semibold">These keys are shown once.</b> They are not stored
                  anywhere and cannot be shown again. Copy them now - closing this loses them, and
                  the only way back is to issue new ones.
                </p>

                <div className="max-h-56 space-y-1 overflow-auto">
                  <LocalReview rows={issued} label="issued team keys" describe={r=>({id:r.key,text:r.email})}>{r => (
                    <div key={r.key} data-testid={`team-key-${r.email}`}
                      className="flex items-center gap-2 rounded-(--radius-control) bg-surface px-2.5 py-1.5">
                      <span className="w-48 flex-none truncate text-[12px] text-ink">{r.email}</span>
                      <code className="min-w-0 flex-1 truncate font-data text-[11.5px] text-ink">
                        {r.issued!.key}
                      </code>
                    </div>
                  )}</LocalReview>
                </div>

                <Button type="button" variant="outline"
                  onClick={async () => {
                    try {
                      await navigator.clipboard.writeText(asHandoverText(results));
                      setCopiedAll(true);
                    } catch { /* refused clipboard: the keys are on screen either way */ }
                  }}>
                  {copiedAll
                    ? <><Check className="mr-1.5 size-3.5" /> Copied all</>
                    : <><Copy className="mr-1.5 size-3.5" /> Copy all {issued.length}</>}
                </Button>
              </>
            )}

            {results.some((r) => r.partial) && (
              <p className="rounded-(--radius-control) bg-warn/10 px-2.5 py-2 text-[11.5px] leading-relaxed text-[#7a5a14]">
                {results.filter((r) => r.partial).map((r) => r.email).join(", ")} joined the team,
                but their key could not be issued. They are on the team already, so add a key from
                their row rather than adding them again.
              </p>
            )}

            {failed.length > 0 && (
              <div className="rounded-(--radius-control) border border-danger/35 bg-danger/[0.05] px-2.5 py-2">
                <p className="text-[12px] font-medium text-danger">
                  {failed.length} could not be added
                </p>
                <LocalReview rows={failed} label="failed team members" describe={r=>({id:r.key,text:r.email,blocking:true})}>{r => (
                  <p key={r.key} className="text-[11.5px] text-ink-soft">
                    {r.email} - {r.error}
                  </p>
                )}</LocalReview>
              </div>
            )}

            <div className="flex justify-end gap-2">
              <Button type="button" variant="ghost" onClick={() => reset()}>Add more</Button>
              <Button type="button" onClick={() => requestClose(false)}>Done</Button>
            </div>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
