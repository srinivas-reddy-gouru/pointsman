import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { QueryProblem } from "@/components/observe/QueryStatus";
import { useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { rules, type LimitRule } from "@/lib/rules";
import {
  distinctPinnedValues, foldWarnPairs, partitionPinned, quantity, ruleSentence,
  windowPhrase, type RenderedRule,
} from "@/lib/ruleSentences";
import { RuleForm } from "@/components/control/RuleForm";
import { Button } from "@/components/ui/button";
import type { LimitLevel } from "@/lib/hierarchy";

/**
 * READ-ONLY: the scope's rules as sentences, beneath the boxes. The boxes stay and render the
 * canonical rows they always rendered; this section says everything else the engine enforces.
 * Creating, editing and deleting are the next commit - the door already has the endpoints.
 *
 * Local rules render as sentences (warn thresholds folded into their budget's sentence by the
 * exact predicate in ruleSentences). A local rule that composes with an inherited one shows
 * both numbers with the binding one clear - the server names the pair (composes_with); the
 * client never decides what a pair is. Everything else inherited sits in its own section above,
 * marked with its scope: separated is the edit affordance, and the single merged truth view
 * already exists on the effective-control surface.
 */

const SCOPE_NOUN: Record<string, string> = { org: "This organization", app: "This app" };
const FROM_LABEL: Record<string, string> = { org: "the organization", root: "the root scope" };

export function RulesSection({ level, id }: { level: LimitLevel; id: string }) {
  const enabled = level === "org" || level === "app";
  const qc = useQueryClient();
  const c = useServerCollection(["limit-rules",level,id], (page,size,search) => rules.page(level,id,page,size,search), enabled);
  const q = c.query;
  // adding = the create form; editingId = one rule's clause form (the steer's landing place too)
  const [adding, setAdding] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const remove = useMutation({
    mutationFn: (ruleId: string) => rules.remove(level, id, ruleId),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["limit-rules", level, id] }),
  });
  if (!enabled) return null;   // user and key scopes have no rules door
  if (q.isLoading) return <div className="h-6" aria-busy="true" />;
  // A failed or malformed read hides the section rather than crashing the limits dialog: the
  // boxes above are the canonical rows and must survive whatever the rules read does.
  if (q.isError) return <QueryProblem title="Could not load policy rules" onRetry={() => void q.refetch()} />;
  if (!q.data) return null;

  const scopeNoun = SCOPE_NOUN[level] ?? "This scope";
  const local = c.visible.filter((r) => !r.inherited);
  const inherited = c.visible.filter((r) => r.inherited);
  const byId = new Map([...c.visible, ...(q.data.references ?? [])].map((r) => [r.id, r]));
  const closeForm = () => { setAdding(false); setEditingId(null); };
  // A SAME-SHAPE CREATE IS A STEER, NOT AN ERROR: the door's 409 names the existing rule, and
  // the form lands the user on that rule's editor instead of showing a failure.
  const steerTo = (ruleId: string) => { setAdding(false); setEditingId(ruleId); c.setSearch(ruleId); };

  const localParts = partitionPinned(local);
  const localRendered = foldWarnPairs(localParts.general);
  const inheritedParts = partitionPinned(inherited);
  const inheritedRendered = foldWarnPairs(inheritedParts.general);

  return (
    <div className="mt-4 space-y-3 border-t border-hairline pt-3" data-testid="rules-section">
      <div className="text-[12px] font-medium text-ink-soft">More specific rules</div>
      <CollectionBrowser collection={c} label="policy rules" />

      {inheritedRendered.length + inheritedParts.perUser.length + inheritedParts.perKey.length > 0 && (
        <div className="space-y-1.5" data-testid="inherited-rules">
          <div className="text-[11px] uppercase tracking-wide text-ink-faint">
            Inherited on this page (not editable here)
          </div>
          {inheritedRendered.map((rr) => (
            <p key={rr.rule.id} className="text-[12.5px] text-ink-soft">
              {ruleSentence(rr.rule, "This scope's parent", rr.warnAt)}
              {rr.rule.from && (
                <span className="ml-1 text-[11px] text-ink-faint">
                  (from {FROM_LABEL[rr.rule.from] ?? rr.rule.from})
                </span>
              )}
            </p>
          ))}
          <PinnedFold rules={inheritedParts.perUser} kind="principal" label="per-user"
            scopeNoun="This scope's parent" testId="inherited-per-user" />
          <PinnedFold rules={inheritedParts.perKey} kind="credential" label="per-key"
            scopeNoun="This scope's parent" testId="inherited-per-key" />
        </div>
      )}

      <div className="space-y-1.5" data-testid="local-rules">
        {localRendered.length + localParts.perUser.length + localParts.perKey.length === 0 ? (
          <p className="text-[12.5px] text-ink-faint">No local rules on this page.</p>
        ) : (
          <>
            {localRendered.map((rr) => (
              <LocalRule key={rr.rule.id} rendered={rr} scopeNoun={scopeNoun} byId={byId}
                editingId={editingId} level={level} id={id}
                onEdit={(ruleId) => { setAdding(false); setEditingId(ruleId); }}
                onDelete={(ruleId) => remove.mutate(ruleId)}
                onDone={closeForm} />
            ))}
            <PinnedFold rules={localParts.perUser} kind="principal" label="per-user"
              scopeNoun={scopeNoun} testId="local-per-user" />
            <PinnedFold rules={localParts.perKey} kind="credential" label="per-key"
              scopeNoun={scopeNoun} testId="local-per-key" />
          </>
        )}
      </div>

      {adding
        ? <RuleForm level={level} id={id} onDone={closeForm} onSteer={steerTo} />
        : (
          <Button variant="ghost" size="sm" onClick={() => { setEditingId(null); setAdding(true); }}>
            Add rule
          </Button>
        )}

      <div className="space-y-0.5 text-[11px] text-ink-faint">
        <p>All rules apply together; this list has no order of precedence.</p>
        <p>Platform and default-key limits come from configuration and are not listed here.</p>
      </div>
    </div>
  );
}

/** A local sentence, with the composure pair on the card where the person who set the tighter
 *  number is looking: "the organization allows $1,000 per day, your $300 applies". Edit and
 *  delete live ONLY here - an inherited rule offers no affordance at all, rather than one that
 *  refuses. A folded pair is one thought and two rules: editing DECOMPOSES it (Edit / Edit
 *  warning), each half saved by its own atomic single-rule write - no compound write is
 *  promised, so none can tear. */
function LocalRule({ rendered, scopeNoun, byId, editingId, level, id, onEdit, onDelete, onDone }: {
  rendered: RenderedRule; scopeNoun: string; byId: Map<string, LimitRule>;
  editingId: string | null; level: LimitLevel; id: string;
  onEdit: (ruleId: string) => void; onDelete: (ruleId: string) => void; onDone: () => void;
}) {
  const r = rendered.rule;
  const ancestor = r.composes_with ? byId.get(r.composes_with) : undefined;
  const warnRule = rendered.warnRuleId ? byId.get(rendered.warnRuleId) : undefined;
  const editingThis = editingId === r.id ? r : editingId === rendered.warnRuleId ? warnRule : undefined;
  return (
    <div>
      <div className="flex items-baseline justify-between gap-2">
        <p className="text-[12.5px] text-ink">{ruleSentence(r, scopeNoun, rendered.warnAt)}</p>
        <span className="flex shrink-0 gap-1.5 text-[11px]">
          <button type="button" className="text-ink-soft underline decoration-dotted"
            onClick={() => onEdit(r.id)}>Edit</button>
          {warnRule && (
            <button type="button" className="text-ink-soft underline decoration-dotted"
              onClick={() => onEdit(warnRule.id)}>Edit warning</button>
          )}
          <button type="button" className="text-ink-soft underline decoration-dotted"
            onClick={() => onDelete(r.id)}>Delete</button>
        </span>
      </div>
      {ancestor && (
        <p className="text-[11.5px] text-ink-faint" data-testid={`composes-${r.id}`}>
          {(ancestor.from && FROM_LABEL[ancestor.from]
            ? FROM_LABEL[ancestor.from].charAt(0).toUpperCase() + FROM_LABEL[ancestor.from].slice(1)
            : "An ancestor")}
          {" allows "}{quantity(ancestor)} {windowPhrase(ancestor.window)},
          {" your "}{quantity(r)} applies.
        </p>
      )}
      {editingThis && (
        <div className="mt-1.5">
          <RuleForm level={level} id={id} existing={editingThis} onDone={onDone} />
        </div>
      )}
    </div>
  );
}

/** The projected pinned rules, folded: a page that lists a hundred and fifty sentences is
 *  unusable for exactly the customers who have the most rules. Collapsed to a one-line summary
 *  with counts; expanding lists the sentences. */
function PinnedFold({ rules: pinned, kind, label, scopeNoun, testId }: {
  rules: LimitRule[]; kind: "principal" | "credential"; label: string;
  scopeNoun: string; testId: string;
}) {
  const [open, setOpen] = useState(false);
  if (pinned.length === 0) return null;
  const owners = distinctPinnedValues(pinned, kind);
  const noun = kind === "principal" ? (owners === 1 ? "user" : "users") : (owners === 1 ? "key" : "keys");
  return (
    <div data-testid={testId}>
      <button type="button" className="text-[12px] text-ink-soft underline decoration-dotted"
        aria-expanded={open} onClick={() => setOpen((o) => !o)}>
        {open ? "Hide" : "Show"} {pinned.length} {label} rule{pinned.length === 1 ? "" : "s"} across {owners} {noun}
      </button>
      {open && (
        <div className="mt-1 space-y-1 pl-3">
          {pinned.map((r) => (
            <p key={r.id} className="text-[12px] text-ink-soft">{ruleSentence(r, scopeNoun)}</p>
          ))}
        </div>
      )}
    </div>
  );
}
