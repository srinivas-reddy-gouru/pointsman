import { useCollection } from "@/lib/useCollection";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { PageTitle } from "@/components/workspace/PageTitle";
import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Boxes, Check, Copy, KeyRound, Search, TriangleAlert } from "lucide-react";
import { cn } from "@/lib/utils";
import { ReadingGuide, Term } from "@/components/observe/ReadingGuide";
import {
  MODALITY_COPY, PARAM_COPY, contextCopy, curlFor, fetchCatalog, isAlias, isGroup,
  sortForDisplay, type CatalogEntry,
} from "@/lib/catalog";

/**
 * Connect > Model catalog - what this gateway can serve, and what to type to use it.
 *
 * <p><b>Why it exists.</b> Every mature gateway ships a consumer-facing model directory (LiteLLM's
 * AI Hub, Portkey's and OpenRouter's model pages). Pointsman had none: Connect > Models is the
 * ADMIN registry EDITOR, so anyone who was not a global admin could not discover what exists, what
 * it costs, or how to call it. The data was already served by {@code GET /v1/models}, an endpoint
 * this dashboard had never once called.
 *
 * <p><b>Why that endpoint and not the registry.</b> Its listing is computed by the same
 * {@code EffectiveAllowSetCalculator} the request pipeline uses - the javadoc says so, and names
 * the bug class it exists to prevent: a listing that offers a model the request path refuses. A
 * catalog built on the registry rows could drift from what actually works; this one cannot.
 *
 * <p><b>The identity nuance is stated, not blurred.</b> A console session is not an
 * {@code ApiKeyAuthentication}, so a cookie-only call falls to the anonymous chain and returns the
 * SERVICEABLE catalog rather than "your" models. Paste a key and the same endpoint answers for that
 * key's effective allowed set. Both are useful; they are different facts, and the page says which
 * one is on screen. Calling the catalog "your models" without a key would be the same class of
 * untruth as the routing page claiming a group would take a request it never sees.
 */
export default function ModelCatalog() {
  const [rawKey, setRawKey] = useState("");
  const [appliedKey, setAppliedKey] = useState<string | null>(null);
  const [search, setSearch] = useState("");
  const [open, setOpen] = useState<string | null>(null);

  const q = useQuery({
    queryKey: ["catalog", appliedKey ? "key" : "anon"],
    queryFn: () => fetchCatalog(appliedKey ?? undefined),
    retry: false,
  });

  const entries = useMemo(() => {
    const all = sortForDisplay(q.data?.data ?? []);
    const needle = search.trim().toLowerCase();
    if (!needle) return all;
    return all.filter((e) =>
      e.id.toLowerCase().includes(needle)
      || (e.family ?? "").toLowerCase().includes(needle)
      || (e.tags ?? []).some((t) => t.toLowerCase().includes(needle)));
  }, [q.data, search]);

  const collection = useCollection(entries, e => e.id);
  const groups = collection.visible.filter(isGroup);
  const models = collection.visible.filter((e) => !isGroup(e) && !isAlias(e));
  const aliases = collection.visible.filter(isAlias);

  return (
    <div className="mx-auto max-w-[1080px]">
      <header className="mb-4">
        <PageTitle page="catalog" className="text-[23px] font-semibold tracking-tight text-ink">Model catalog</PageTitle>
        <p className="mt-1 max-w-[72ch] text-[13.5px] text-ink-soft">
          Everything you can ask this gateway for, what each one costs, and the exact name to put in
          your request.
        </p>
      </header>

      {/* Which of the two facts is on screen. Never blurred into "your models". */}
      <section className={cn("mb-4 rounded-(--radius-card) border px-4 py-3",
        appliedKey ? "border-primary/40 bg-primary-wash/40" : "border-hairline bg-surface/60")}>
        <div className="flex flex-wrap items-start gap-3">
          <KeyRound aria-hidden className={cn("mt-0.5 size-4 flex-none",
            appliedKey ? "text-primary-deep" : "text-ink-faint")} />
          <div className="min-w-0 flex-1">
            <p data-testid="catalog-scope" className="text-[12.5px] leading-relaxed text-ink-soft">
              {appliedKey ? (
                <>
                  <b className="font-medium text-ink">Showing what one key can reach.</b>{" "}
                  This is that key's effective allowed set, worked out by the same code the request
                  path uses - so anything listed here really will answer, and anything missing really
                  would be refused.
                </>
              ) : (
                <>
                  <b className="font-medium text-ink">Showing everything this gateway can serve.</b>{" "}
                  Your sign-in is not an API key, so this is the whole serviceable catalog rather
                  than what any particular key may use. Paste a key to see what it can actually
                  reach.
                </>
              )}
            </p>
            <div className="mt-2 flex flex-wrap items-center gap-2">
              <input
                type="password" value={rawKey} onChange={(e) => setRawKey(e.target.value)}
                placeholder="paste an API key to narrow this" aria-label="API key"
                className="min-w-0 flex-1 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5 font-data text-[12px] text-ink outline-none focus-visible:ring-2 focus-visible:ring-primary/40" />
              <button type="button" data-testid="catalog-apply-key"
                onClick={() => setAppliedKey(rawKey.trim() || null)}
                disabled={!rawKey.trim()}
                className="rounded-(--radius-control) bg-primary px-3 py-1.5 text-[12.5px] font-semibold text-white transition-opacity hover:opacity-90 disabled:opacity-40">
                Check this key
              </button>
              {appliedKey && (
                <button type="button" onClick={() => { setAppliedKey(null); setRawKey(""); }}
                  className="rounded-(--radius-control) border border-hairline px-3 py-1.5 text-[12.5px] font-medium text-ink-soft hover:text-ink">
                  Show everything
                </button>
              )}
            </div>
            <p className="mt-1.5 text-[11px] text-ink-faint">
              The key is used for this one lookup and is never stored or logged by this page.
            </p>
          </div>
        </div>
      </section>

      <div className="mb-3 flex items-center gap-2 rounded-(--radius-control) border border-hairline bg-ground px-2.5 py-1.5">
        <Search aria-hidden className="size-3.5 flex-none text-ink-faint" />
        <input value={search} onChange={(e) => { setSearch(e.target.value); collection.setPage(0); }}
          placeholder="Search by name, family or tag" aria-label="Search the catalog"
          className="min-w-0 flex-1 bg-transparent text-[13px] text-ink outline-none" />
        <span className="flex-none font-data text-[11.5px] text-ink-faint">{entries.length}</span>
      </div>

      {q.isError && (
        <p role="alert" className="rounded-(--radius-card) border border-danger/35 bg-danger/[0.05] px-4 py-3 text-[12.5px] text-danger">
          {q.error instanceof Error ? q.error.message : "the catalog could not be read"}
        </p>
      )}

      {q.isLoading && <div className="h-40" aria-busy="true" />}

      {q.data && entries.length === 0 && (
        <p className="rounded-(--radius-card) border border-hairline bg-surface/50 px-4 py-6 text-center text-[13px] text-ink-soft">
          {search
            ? "Nothing matches that search."
            : appliedKey
              ? "This key cannot reach any model. Its allow-list is empty, or every model it names has been retired."
              : "No models are registered yet. An admin adds them under Connect > Models."}
        </p>
      )}

      {q.data && <CollectionBrowser collection={collection} label="catalog entries" hideSearch />}
      <div className="space-y-5">
        {groups.length > 0 && (
          <Band title="Groups" note="Ask for one of these and the gateway picks a model for you.">
            {groups.map((e) => <EntryCard key={e.id} entry={e} open={open === e.id}
              onToggle={() => setOpen(open === e.id ? null : e.id)} />)}
          </Band>
        )}
        {models.length > 0 && (
          <Band title="Models" note="Ask for one of these by name and you get exactly it.">
            {models.map((e) => <EntryCard key={e.id} entry={e} open={open === e.id}
              onToggle={() => setOpen(open === e.id ? null : e.id)} />)}
          </Band>
        )}
        {aliases.length > 0 && (
          <Band title="Old names that still work"
            note="These resolve to something else. They keep working, but new code should use the name they point at.">
            {aliases.map((e) => <EntryCard key={e.id} entry={e} open={open === e.id}
              onToggle={() => setOpen(open === e.id ? null : e.id)} />)}
          </Band>
        )}
      </div>

      <div className="mt-5">
        <ReadingGuide summary="What is the difference between a model, a group and an old name?">
          <Term label="A model">
            is one specific AI you can send a question to. Ask for it by name and that is exactly
            what answers.
          </Term>
          <Term label="A group">
            is a shortlist someone set up. Ask for the group and the gateway chooses one of its
            models for you - by price, by speed, or by what it has learned works best. Use a group
            when you do not want to care which model answers; use a model when you do.
          </Term>
          <Term label="An old name">
            is a name that used to be a model and now points at one. Existing code keeps working, so
            nothing breaks, but the name it points at is the one to write down.
          </Term>
          <Term label="Why this list may be shorter than you expect">
            Every key is limited to a set of models. Without a key this page shows everything the
            gateway could serve; with one, it shows only what that key may reach - which is also
            exactly what it would get if it asked.
          </Term>
        </ReadingGuide>
      </div>
    </div>
  );
}

function Band({ title, note, children }: {
  title: string; note: string; children: React.ReactNode;
}) {
  return (
    <section>
      <div className="mb-1.5">
        <h2 className="text-[13px] font-semibold text-ink">{title}</h2>
        <p className="text-[11.5px] text-ink-soft">{note}</p>
      </div>
      <div className="space-y-1.5">{children}</div>
    </section>
  );
}

function EntryCard({ entry, open, onToggle }: {
  entry: CatalogEntry; open: boolean; onToggle: () => void;
}) {
  const [copied, setCopied] = useState(false);
  const group = isGroup(entry);
  const alias = isAlias(entry);
  const ctx = contextCopy(entry.context);

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(curlFor(entry.id));
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } catch { /* a refused clipboard leaves the snippet on screen */ }
  };

  return (
    <div data-testid={`catalog-${entry.id}`}
      className="overflow-hidden rounded-(--radius-card) border border-hairline bg-ground shadow-(--shadow-card)">
      <button type="button" onClick={onToggle} aria-expanded={open}
        className="flex w-full flex-wrap items-center gap-x-3 gap-y-1.5 px-4 py-2.5 text-left hover:bg-surface/60">
        <span aria-hidden className={cn("flex size-7 flex-none items-center justify-center rounded-lg",
          group ? "bg-primary text-white" : alias ? "bg-surface text-ink-faint" : "bg-primary-wash text-primary-deep")}>
          <Boxes className="size-3.5" />
        </span>
        <span className="min-w-0 flex-1">
          <span className="block truncate font-data text-[13px] font-medium text-ink">{entry.id}</span>
          {alias && entry.alias_for && (
            <span className="block text-[11.5px] text-ink-faint">
              points at <span className="font-data">{entry.alias_for}</span>
            </span>
          )}
          {!alias && (entry.family || entry.owned_by) && (
            <span className="block truncate text-[11.5px] text-ink-faint">
              {entry.family ?? entry.owned_by}
            </span>
          )}
        </span>

        {ctx && <Fact>{ctx}</Fact>}
        {entry.cost_per_1k != null && (
          <Fact><span className="font-data">${entry.cost_per_1k}</span> / 1k</Fact>
        )}
        {entry.tier && <Fact>{entry.tier}</Fact>}
        {(entry.params ?? []).slice(0, 2).map((p) => (
          <Fact key={p}>{PARAM_COPY[p] ?? p.toLowerCase()}</Fact>
        ))}
        {alias && (
          <span className="flex items-center gap-1 rounded-full bg-warn/12 px-2 py-0.5 text-[10.5px] font-medium text-[#8a6417]">
            <TriangleAlert className="size-3" /> old name
          </span>
        )}
      </button>

      {open && (
        <div className="border-t border-hairline bg-surface/40 px-4 py-3">
          <div className="flex flex-wrap gap-x-6 gap-y-1.5 text-[11.5px] text-ink-soft">
            {entry.owned_by && <Detail label="Provider">{entry.owned_by}</Detail>}
            {entry.modality?.length && (
              <Detail label="Understands">
                {entry.modality.map((m) => MODALITY_COPY[m] ?? m.toLowerCase()).join(", ")}
              </Detail>
            )}
            {entry.params?.length && (
              <Detail label="Supports">
                {entry.params.map((p) => PARAM_COPY[p] ?? p.toLowerCase()).join(", ")}
              </Detail>
            )}
            {entry.aliases?.length && (
              <Detail label="Also answers to">
                <span className="font-data">{entry.aliases.join(", ")}</span>
              </Detail>
            )}
            {group && <Detail label="What this is">a shortlist - the gateway picks one for you</Detail>}
          </div>

          <div className="mt-2.5">
            <div className="mb-1 flex items-center justify-between">
              <span className="text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-faint">
                Call it like this
              </span>
              <button type="button" onClick={copy}
                aria-label={`Copy the request for ${entry.id}`}
                className="flex items-center gap-1 rounded px-1.5 py-0.5 text-[11.5px] text-ink-faint hover:bg-primary-wash hover:text-primary-deep">
                {copied ? <><Check className="size-3" /> copied</> : <><Copy className="size-3" /> copy</>}
              </button>
            </div>
            <pre className="overflow-x-auto rounded-(--radius-control) border border-hairline bg-ground px-3 py-2 font-data text-[11px] leading-relaxed text-ink">
{curlFor(entry.id)}
            </pre>
          </div>
        </div>
      )}
    </div>
  );
}

function Fact({ children }: { children: React.ReactNode }) {
  return (
    <span className="flex-none rounded-full bg-surface px-2 py-0.5 text-[10.5px] text-ink-soft">
      {children}
    </span>
  );
}

function Detail({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <span>
      <span className="text-ink-faint">{label}: </span>
      <span className="text-ink">{children}</span>
    </span>
  );
}
