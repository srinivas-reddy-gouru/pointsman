import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { control, type TenantGuardrailWrite, type WorkspaceRuleView } from "@/lib/control";
import { TenantParamControls, type CommitFn } from "@/pages/control/TenantGuardrails";
import { cn } from "@/lib/utils";

/**
 * A TEAM CAN SEE ITS OWN GUARDRAILS - the tenant page one level down, with the third level the
 * reader needs: global, organisation and team, and WHICH ONE IS IN FORCE on each facet. The
 * binding level comes from the SERVER's resolver (prefix folds of its own operators); this page
 * never refolds - four declared operators re-implemented here would drift the first time one
 * changed.
 *
 * THE RELAX RULING, MADE PLAIN: a tenant may be granted the right to loosen a policy, but that
 * right does not propagate downward - a team may only tighten, whatever the rule's policy says.
 * Every row says so, rather than letting a team lead discover it by being refused.
 *
 * Plain ASCII copy throughout.
 */

const LEVEL_LABEL: Record<string, string> = {
  global: "the gateway",
  organization: "the organisation",
  team: "this team",
};

export default function TeamGuardrails({ workspaceId, workspaceName }: {
  workspaceId: string; workspaceName: string;
}) {
  const qc = useQueryClient();
  const q = useQuery({
    queryKey: ["workspace-guardrails", workspaceId],
    queryFn: () => control.workspaceGuardrails(workspaceId),
  });
  const save = useMutation({
    mutationFn: ({ rule, body }: { rule: string; body: TenantGuardrailWrite }) =>
      control.updateWorkspaceGuardrail(rule, workspaceId, body),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["workspace-guardrails", workspaceId] }),
  });
  if (q.isError) return <QueryProblem title="Could not load guardrails" onRetry={() => void q.refetch()} />;
  if (q.isLoading || !q.data) return <QueryLoading label="Loading guardrails..." />;

  return (
    <div className="space-y-3" data-testid="team-guardrails">
      <div>
        <h2 className="text-[15px] font-semibold text-ink">Guardrails for {workspaceName}</h2>
        <p className="text-[12px] text-ink-soft">
          All rules apply together; nothing here is ordered. Teams may only tighten what the
          gateway and the organisation allow: enable a rule, upgrade monitor to enforce, or
          lower a cap - never the reverse.
        </p>
      </div>
      {q.data.map((r) => (
        <TeamRuleRow key={r.rule} r={r}
          onSave={(rule, body) => save.mutate({ rule, body })} />
      ))}
      {save.isError && (
        <p role="alert" className="text-[11.5px] font-medium text-danger">{(save.error as Error).message}</p>
      )}
    </div>
  );
}

const from = (level: string): string => `from ${LEVEL_LABEL[level] ?? level}`;

function TeamRuleRow({ r, onSave }: {
  r: WorkspaceRuleView; onSave: (rule: string, body: TenantGuardrailWrite) => void;
}) {
  const commit: CommitFn = (patch) => onSave(r.rule, buildWrite(r, patch));
  // the value the level ABOVE wrote - the organisation's row where one exists, else the
  // gateway's floor. Displayed, never folded: the row's own number, the limits-pair precedent.
  const capAbove = r.tenant?.params.max ?? r.global.params.max;
  const maxBinding = r.binding.params["max"] ?? "global";
  const relaxNote = r.tenant_policy === "tenant_may_relax"
    ? "Your organisation may relax this rule; this team may only tighten it."
    : "This team may only tighten this rule.";

  return (
    <div data-testid="team-rule" data-rule={r.rule}
      className="space-y-2 rounded-[14px] border border-hairline bg-white px-5 py-4">
      <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
        <span className="text-[13px] font-semibold text-ink">{r.rule}</span>
        <span className="text-[11px] uppercase tracking-wide text-ink-faint">{r.stage}</span>
        <span className="text-[12px] text-ink-soft">
          {r.effective.enabled ? "on" : "off"}{" "}
          <em className="not-italic text-ink-faint" data-testid={`badge-enabled-${r.rule}`}>
            ({from(r.binding.enabled)})
          </em>
        </span>
        <span className="text-[12px] text-ink-soft">
          {r.effective.mode}{" "}
          <em className="not-italic text-ink-faint" data-testid={`badge-mode-${r.rule}`}>
            ({from(r.binding.mode)})
          </em>
        </span>
      </div>

      {r.effective.params.max !== undefined && (
        <div className="text-[12px] text-ink-soft">
          max {String(r.effective.params.max)}{" "}
          <em className="not-italic text-ink-faint" data-testid={`badge-max-${r.rule}`}>
            ({from(maxBinding)})
          </em>
          {maxBinding === "team" && (
            <p className="text-[11.5px] text-ink-faint" data-testid={`pair-max-${r.rule}`}>
              {r.tenant?.params.max !== undefined ? "The organisation allows" : "The gateway allows"}
              {" "}{String(capAbove)}, your {String(r.effective.params.max)} applies.
            </p>
          )}
        </div>
      )}

      <div className="flex flex-wrap items-center gap-3">
        <label className={cn("flex items-center gap-1.5 text-[12px]", r.effective.enabled && "text-ink-soft")}>
          <input type="checkbox" checked={r.effective.enabled}
            aria-label={`${r.rule} enabled`}
            onChange={(e) => commit({ enabled: e.target.checked })} />
          enabled
        </label>
        <select aria-label={`${r.rule} mode`}
          className="rounded-control border border-hairline bg-surface px-2 py-1 text-[12px]"
          value={r.effective.mode}
          onChange={(e) => commit({ mode: e.target.value as "monitor" | "enforce" })}>
          <option value="monitor">monitor</option>
          <option value="enforce">enforce</option>
        </select>
        <TenantParamControls r={r} relax={false}
          capCeiling={typeof capAbove === "number" ? capAbove : undefined}
          commit={commit} />
      </div>

      <p className="text-[11px] text-ink-faint" data-testid={`tighten-${r.rule}`}>{relaxNote}</p>
    </div>
  );
}

/** The team's write body, the tenant page's builder one level down: the effective values seed
 *  the row, the patch lands on top. */
function buildWrite(
  r: WorkspaceRuleView,
  patch: Partial<TenantGuardrailWrite> & { param?: Record<string, unknown> },
): TenantGuardrailWrite {
  const params: Record<string, unknown> = {};
  if (r.rule === "max-messages" || r.rule === "max-response-tokens") {
    if (r.effective.params.max !== undefined) params.max = r.effective.params.max;
  }
  if (r.rule === "allowed-models") {
    if (Array.isArray(r.effective.params.models)) params.models = r.effective.params.models;
  }
  Object.assign(params, patch.param ?? {});
  return {
    enabled: patch.enabled ?? r.effective.enabled,
    mode: patch.mode ?? r.effective.mode,
    params,
  };
}
