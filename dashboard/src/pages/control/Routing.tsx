import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { AlertTriangle, Archive, ChevronDown, ChevronRight } from "lucide-react";
import { control, type ConfigEntry, type GroupValue } from "@/lib/control";
import { ConfigCard, ConfigRow, MutabilityBadge } from "@/components/control/ConfigEntry";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import { cn } from "@/lib/utils";
import {
  FALLBACK_RUNGS, SEED_ONLY_KEYS, STAGES, STRATEGIES, STRATEGY_KIND_COPY, type StrategyDoc,
} from "@/pages/control/routingCopy";

/**
 * Control > Routing - how a request becomes a model call.
 *
 * <p><b>What changed and why.</b> This page used to be a config dump: a default-strategy chip, a
 * groups table, and one catch-all card of twelve key/value rows. Every value on it was true, and
 * none of it answered the question an operator actually arrives with - which is not "what is
 * pointsman.fallback.allow-tier-up set to" but "what happens to my request". A reader who did not
 * already know the routing model could not learn it here, and a reader who did had no need of it.
 *
 * <p>So the page is now the REQUEST'S JOURNEY: four stages, in the order the gateway executes them,
 * each stating what happens and carrying the live config that governs it inline. The values are the
 * same values, still read-only; what is new is that each one sits beside the thing it controls.
 *
 * <p>Three fixes beyond the reordering:
 * <ul>
 *   <li>The strategy was a bare string. "weighted-random" says nothing about what the router is
 *       doing or what else it could do, so all ten strategies are documented with the active one
 *       called out among them.</li>
 *   <li>The fallback ladder was one integer - max-attempts - standing in for a seven-rung
 *       mechanism. The rungs are now named, in the order they are walked.</li>
 *   <li>{@code default-provider} and {@code rules} are COLD-BOOT SEED patterns: they seed an empty
 *       registry once and are ignored forever after. The old page listed them beside live values,
 *       which is how config that does nothing gets read as config that does.</li>
 * </ul>
 *
 * <p>Still read-only, and for the unchanged reason: routing config is boot/refreshable, so an edit
 * control here would be a control that lies. Only the explanation of that is better.
 */
export default function ControlRouting() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const entries = q.data.routing;

  const byKey = new Map(entries.map((e) => [e.key, e]));
  const strategy = byKey.get("pointsman.routing.default-strategy");
  const groups = entries.filter((e) => e.key.startsWith("pointsman.routing.groups."));
  const seedOnly = entries.filter((e) => SEED_ONLY_KEYS.has(e.key));

  // Anything no stage claims, and which is neither a group nor a seed pattern. Empty against
  // today's server; kept so a key added later surfaces here rather than vanishing off the page.
  const claimed = new Set(STAGES.flatMap((s) => s.keys));
  const unclaimed = entries.filter(
    (e) => !claimed.has(e.key)
      && !e.key.startsWith("pointsman.routing.groups.")
      && !SEED_ONLY_KEYS.has(e.key));

  return (
    <div className="mx-auto max-w-[900px] space-y-5">
      <header>
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Routing</h1>
        <p className="mt-1 max-w-[70ch] text-sm text-ink-soft">
          What happens between a request arriving and a provider being called: the model name is
          resolved, the deployments that could serve it are assembled, one is chosen, and if that
          call fails the fallback ladder finds the next. This page walks those four stages, with the
          engine's live configuration shown against the stage it governs.
        </p>
      </header>

      <ReadingGuide summary="New to this page? Why nothing here is editable, and what the badges mean">
        <Term label="Everything here is read-only, on purpose.">
          Routing config is loaded at boot or on an operator refresh, not from the database. An edit
          box on this page would accept a change the running engine would ignore - a control that
          lies. Where routing IS database truth it is editable: the candidates inside a model group
          are registry rows, under Connect.
        </Term>
        <Term label="The badges say how a value changes.">
          <b className="font-medium text-ink">set in gateway config</b> needs a restart.{" "}
          <b className="font-medium text-ink">refreshable</b> rebinds on the operator's refresh call.{" "}
          <b className="font-medium text-ink">live</b> can be retuned on a running instance.
        </Term>
        <Term label="A strategy chooses; the ladder recovers.">
          Different mechanisms, worth keeping apart. The strategy runs once per request, over healthy
          candidates, and decides who serves it. The ladder runs only after a call has already
          failed, and its job is to find anyone who can still answer.
        </Term>
      </ReadingGuide>

      {STAGES.map((stage) => (
        <Stage key={stage.n} n={stage.n} title={stage.title} question={stage.question} body={stage.body}
          entries={stage.keys.map((k) => byKey.get(k)).filter((e): e is ConfigEntry => !!e)}>
          {stage.n === 2 && <GroupsBlock groups={groups} />}
          {stage.n === 3 && <StrategyBlock active={String(strategy?.value ?? "weighted-random")} entry={strategy} />}
          {stage.n === 4 && <LadderBlock />}
        </Stage>
      ))}

      {unclaimed.length > 0 && <ConfigCard title="Other routing configuration" entries={unclaimed} />}

      <SeedOnlyDisclosure entries={seedOnly} />
    </div>
  );
}

/** One stage of the journey: the question it answers, then the config that answers it. */
function Stage({ n, title, question, body, entries, children }: {
  n: number; title: string; question: string; body: string;
  entries: ConfigEntry[]; children?: React.ReactNode;
}) {
  return (
    <section data-testid={`routing-stage-${n}`}
      className="overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
      <header className="flex items-start gap-3 border-b border-hairline px-4 py-3.5">
        <span aria-hidden
          className="mt-0.5 flex size-6 flex-none items-center justify-center rounded-full bg-primary-wash text-[12px] font-semibold text-primary-deep">
          {n}
        </span>
        <div className="min-w-0">
          <h2 className="text-[15px] font-semibold text-ink">{title}</h2>
          <p className="mt-0.5 text-[12.5px] font-medium text-ink-soft">{question}</p>
          <p className="mt-1.5 max-w-[68ch] text-[12.5px] leading-relaxed text-ink-soft">{body}</p>
        </div>
      </header>
      {children}
      {entries.length > 0 && <div className="border-t border-hairline">{entries.map((e) => <ConfigRow key={e.key} entry={e} />)}</div>}
    </section>
  );
}

/** Stage 2's payload: the model groups, as the engine runs them. */
function GroupsBlock({ groups }: { groups: ConfigEntry[] }) {
  if (groups.length === 0) {
    return (
      <p data-testid="routing-no-groups" className="px-4 py-4 text-[12.5px] leading-relaxed text-ink-soft">
        <b className="font-medium text-ink">No model groups are configured</b>, so this stage does
        nothing: every request routes by its resolved model's own registry row, and there is never a
        field of candidates to choose between. Stage 3's strategy has no effect until a group exists.
      </p>
    );
  }
  return (
    <div className="px-4 py-3.5">
      <div className="mb-2 text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
        {groups.length} model group{groups.length === 1 ? "" : "s"}
      </div>
      <div className="space-y-2.5">{groups.map((g) => <GroupCard key={g.key} entry={g} />)}</div>
    </div>
  );
}

function GroupCard({ entry }: { entry: ConfigEntry }) {
  const g = entry.value as GroupValue;
  const name = entry.key.replace("pointsman.routing.groups.", "");
  const weighted = g.candidates.filter((c) => c.weight != null);
  const total = weighted.reduce((sum, c) => sum + (c.weight ?? 0), 0);
  // Only weighted-random consumes weights. Drawing a share bar under any other strategy would be
  // a picture of a rule that is not running.
  const weightsApply = g.strategy == null || g.strategy === "weighted-random";

  return (
    <div data-testid={`routing-group-${name}`}
      className="rounded-(--radius-control) border border-hairline bg-surface/60 px-3.5 py-3">
      <div className="flex flex-wrap items-baseline gap-x-2.5 gap-y-1">
        <span className="font-data text-[13px] font-medium text-ink">{name}</span>
        <span className="rounded-full bg-ground px-2 py-0.5 font-data text-[11px] text-ink-soft">
          {g.strategy ?? "default strategy"}
        </span>
        {g.learned_weights && (
          <span className="rounded-full bg-primary-wash px-2 py-0.5 text-[10.5px] font-medium text-primary-deep"
            title="The bandit's learned weights feed this group's candidate weighting.">
            learned weights
          </span>
        )}
      </div>
      {g.description && <p className="mt-1 text-[12px] text-ink-soft">{g.description}</p>}

      <p className="mt-2 text-[11.5px] text-ink-faint">
        {g.when
          ? <>Applies when <code className="font-data text-ink-soft">{g.when}</code></>
          : <>Applies to every request that resolves into this group.</>}
      </p>

      <div className="mt-2 space-y-1">
        {g.candidates.map((c) => {
          const share = weightsApply && total > 0 && c.weight != null
            ? Math.round((c.weight / total) * 100) : null;
          return (
            <div key={`${c.provider}/${c.model}`} className="flex flex-wrap items-center gap-2">
              <span className="w-[200px] flex-none truncate font-data text-[12px] text-ink-soft">
                {c.provider} / {c.model}
              </span>
              {/* A weight of 7 means nothing on its own; the share against its siblings does. */}
              {share != null && (
                <>
                  <span className="h-1.5 w-[110px] overflow-hidden rounded-full bg-hairline">
                    <span className="block h-full rounded-full bg-primary" style={{ width: `${share}%` }} />
                  </span>
                  <span className="font-data text-[11px] text-ink-faint">~{share}% of traffic</span>
                </>
              )}
              {share == null && c.weight != null && (
                <span className="font-data text-[11px] text-ink-faint">weight {c.weight}</span>
              )}
            </div>
          );
        })}
      </div>

      {!weightsApply && weighted.length > 0 && (
        <p data-testid="routing-weights-unused"
          className="mt-1.5 flex items-start gap-1.5 text-[11px] leading-relaxed text-[#9a6516]">
          <AlertTriangle aria-hidden className="mt-0.5 size-3 flex-none" />
          <span>
            Weights are declared here but <b className="font-medium">{g.strategy}</b> does not read
            them - only weighted-random splits traffic by weight.
          </span>
        </p>
      )}
    </div>
  );
}

/** Stage 3's payload: what the active strategy is, and what the alternatives would do instead. */
function StrategyBlock({ active, entry }: { active: string; entry?: ConfigEntry }) {
  const [open, setOpen] = useState(false);
  const doc = STRATEGIES.find((s) => s.name === active);
  return (
    <div className="border-t border-hairline px-4 py-3.5">
      <div className="flex flex-wrap items-center gap-2.5">
        <span className="text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
          Default strategy
        </span>
        <span className="font-data text-sm font-semibold text-ink">{active}</span>
        {entry && <MutabilityBadge mutability={entry.mutability} />}
      </div>

      {doc
        ? <p className="mt-1.5 max-w-[68ch] text-[12.5px] leading-relaxed text-ink-soft">{doc.summary}</p>
        : (
          <p data-testid="routing-unknown-strategy"
            className="mt-1.5 flex max-w-[68ch] items-start gap-1.5 text-[12.5px] leading-relaxed text-[#9a6516]">
            <AlertTriangle aria-hidden className="mt-0.5 size-3.5 flex-none" />
            <span>
              No strategy by this name is registered. The engine resolves an unknown name to its own
              default rather than failing, so traffic is flowing - but not by the rule written here.
              Check the spelling against the list below.
            </span>
          </p>
        )}
      <p className="mt-1 text-[11.5px] text-ink-faint">Used by any group that names no strategy of its own.</p>

      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="mt-2.5 inline-flex items-center gap-1 text-[12px] font-medium text-primary-deep hover:underline">
        {open ? <ChevronDown aria-hidden className="size-3.5" /> : <ChevronRight aria-hidden className="size-3.5" />}
        All {STRATEGIES.length} strategies, and when to use each
      </button>

      {open && (
        <ul className="mt-2 space-y-1.5">
          {STRATEGIES.map((s) => <StrategyRow key={s.name} doc={s} active={s.name === active} />)}
        </ul>
      )}
    </div>
  );
}

function StrategyRow({ doc, active }: { doc: StrategyDoc; active: boolean }) {
  return (
    <li className={cn("rounded-(--radius-control) border px-3 py-2",
      active ? "border-primary/40 bg-primary-wash/40" : "border-hairline bg-surface/50")}>
      <div className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
        <span className="font-data text-[12.5px] font-medium text-ink">{doc.name}</span>
        <span className="rounded-full bg-ground px-1.5 py-0.5 text-[10px] font-medium text-ink-faint"
          title={STRATEGY_KIND_COPY[doc.kind]}>
          {doc.kind}
        </span>
        {active && (
          <span className="rounded-full bg-primary-wash px-1.5 py-0.5 text-[10px] font-medium text-primary-deep">
            in use
          </span>
        )}
      </div>
      <p className="mt-0.5 text-[12px] leading-relaxed text-ink-soft">{doc.summary}</p>
      <p className="mt-0.5 text-[11.5px] leading-relaxed text-ink-faint">{doc.useWhen}</p>
    </li>
  );
}

/** Stage 4's payload: the ladder, named rung by rung. */
function LadderBlock() {
  return (
    <div className="border-t border-hairline px-4 py-3.5">
      <div className="mb-2 text-[11px] font-semibold uppercase tracking-[0.07em] text-ink-faint">
        The fallback ladder, in the order it is walked
      </div>
      <ol className="space-y-1.5">
        {FALLBACK_RUNGS.map((rung, i) => (
          <li key={rung.label} className="flex gap-2.5">
            <span aria-hidden
              className="mt-0.5 flex size-4 flex-none items-center justify-center rounded-full bg-surface text-[10px] font-semibold text-ink-faint">
              {i}
            </span>
            <div className="min-w-0">
              <span className="text-[12.5px] font-medium text-ink">{rung.label}</span>
              <p className="text-[11.5px] leading-relaxed text-ink-faint">{rung.detail}</p>
            </div>
          </li>
        ))}
      </ol>
      <p className="mt-2.5 max-w-[68ch] text-[11.5px] leading-relaxed text-ink-faint">
        A rung with nothing configured behind it is skipped, not failed - a model with no declared
        fallback chain simply yields an empty rung. Every rung applies the same eligibility gate, so
        an operator's declared chain changes the ORDER candidates are tried in, never WHICH ones are
        allowed.
      </p>
    </div>
  );
}

/**
 * The cold-boot seed patterns, folded away and named for what they are.
 *
 * <p>These two keys read exactly like live routing rules and are not. The server's own description
 * says so, but the old page printed that description in a row among ten other rows, where it was
 * one more line of grey text. Collapsed and labelled, the distinction survives being skimmed.
 */
function SeedOnlyDisclosure({ entries }: { entries: ConfigEntry[] }) {
  const [open, setOpen] = useState(false);
  if (entries.length === 0) return null;
  return (
    <section data-testid="routing-seed-only" className="rounded-(--radius-card) border border-hairline bg-surface/50">
      <button type="button" onClick={() => setOpen((v) => !v)} aria-expanded={open}
        className="flex w-full items-start gap-2.5 px-4 py-3 text-left">
        <Archive aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />
        <div className="min-w-0 flex-1">
          <span className="text-[13px] font-medium text-ink">
            Cold-boot seed patterns ({entries.length}) - not live routing
          </span>
          <p className="mt-0.5 max-w-[68ch] text-[12px] leading-relaxed text-ink-soft">
            These seed an empty registry on first boot and are ignored on every request afterwards.
            Changing them does not change how anything routes today.
          </p>
        </div>
        {open ? <ChevronDown aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />
              : <ChevronRight aria-hidden className="mt-0.5 size-4 flex-none text-ink-faint" />}
      </button>
      {open && <div className="border-t border-hairline">{entries.map((e) => <ConfigRow key={e.key} entry={e} />)}</div>}
    </section>
  );
}
