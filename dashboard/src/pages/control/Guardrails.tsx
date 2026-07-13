import { useQuery } from "@tanstack/react-query";
import { control } from "@/lib/control";
import { cn } from "@/lib/utils";

/**
 * Control › Guardrails — the flow (P5a amendment; reference:
 * design-prototypes/guardrails-flow.html). One request, flowing top to bottom through the
 * chain: 3D gate cards joined by soft-blue threads, phase moments (arrives / model / returns),
 * disabled rules ghosted with the flow routed past them on dashed threads.
 *
 * THE ORDER IS DATA, NOT LAYOUT: cards sort by each rule's (stage, order) as served by the
 * effective endpoint — which reads them from the SAME Guardrail beans the pipeline walks
 * (GuardrailService.sortedFor). The prototype's guessed order is void; a rule added with
 * order()=175 lands in the right slot here with zero frontend change. A flow diagram in the
 * wrong order is a lying diagram.
 *
 * Read surface only: NO toggles (boot-bound rules; a toggle here would be a lying control —
 * P5b's DB migration earns the real ones). Monochrome: white, the one blue, hairlines.
 * 3D lives on the cards; threads are static; hover lifts under the motion tokens;
 * reduced-motion collapses transitions globally.
 */

interface RuleValue {
  enabled: boolean;
  mode: "enforce" | "monitor";
  stage: "input" | "output";
  order: number;
  [param: string]: unknown;
}

/** The human "guards against" line per rule (the teaching register). */
const GUARDS: Record<string, React.ReactNode> = {
  "allowed-models": <>A request asking for a <b>model you never approved</b>.</>,
  "max-messages": <>A conversation that <b>grows without end</b>.</>,
  "blocked-pattern": <>A prompt containing <b>phrases you've banned</b>.</>,
  "prompt-injection-heuristic": <>A prompt trying to <b>hijack the model's instructions</b>.</>,
  "pii": <><b>Emails, SSNs, card numbers</b> riding in prompts.</>,
  "secrets": <>Someone <b>pasting an API key or token</b> into a prompt.</>,
  "max-response-tokens": <>A request asking for an <b>enormous response</b>.</>,
  "response-blocked-pattern": <>A response containing <b>phrases you've banned</b>.</>,
  "response-pii": <>The model <b>echoing personal data</b> back out.</>,
};

export default function ControlGuardrails() {
  const q = useQuery({ queryKey: ["control-effective"], queryFn: control.effective });
  if (q.isLoading || !q.data) return <div className="h-40" aria-busy="true" />;
  const entries = q.data.guardrails;

  const chain = Object.fromEntries(entries
    .filter((e) => !e.key.includes(".rules."))
    .map((e) => [e.key.replace("illg.guardrails.", ""), e.value]));

  // THE data-driven sequence: (stage, order) — never a hardcoded list
  const rules = entries
    .filter((e) => e.key.includes(".rules."))
    .map((e) => ({ name: e.key.replace("illg.guardrails.rules.", ""), v: e.value as RuleValue, entry: e }))
    .sort((a, b) => (a.v.stage === b.v.stage ? a.v.order - b.v.order : a.v.stage === "input" ? -1 : 1));
  const request = rules.filter((r) => r.v.stage === "input");
  const response = rules.filter((r) => r.v.stage === "output");

  return (
    <div className="pb-16">
      <div className="mx-auto max-w-[640px] text-center">
        <h1 className="text-[21px] font-semibold tracking-[-0.01em] text-ink">Guardrails</h1>
        <p className="mt-2 text-[13.5px] leading-relaxed text-ink-soft">
          One request, flowing top to bottom through the chain.{" "}
          <b className="font-semibold text-ink">enforce</b> gates can stop it;{" "}
          <b className="font-semibold text-ink">monitor</b> gates watch and log, never block; a{" "}
          <b className="font-semibold text-ink">disabled</b> gate steps aside and the flow routes
          past it. All of this is gateway config today — a restart changes it, this page tells
          the truth about it.
        </p>

        {/* the chainbar: the three chain-level entries */}
        <div data-testid="chainbar"
          className="mx-auto mt-5 flex w-fit items-center gap-5 rounded-xl border border-hairline bg-surface px-4 py-2.5 text-[12.5px] text-ink-soft">
          <span className="flex items-center gap-1.5">
            <span aria-hidden className={cn("size-2 rounded-full", chain["enabled"] ? "bg-primary" : "bg-hairline")} />
            chain <b className="font-data font-medium text-ink">{chain["enabled"] ? "on" : "off"}</b>
          </span>
          <span>override <b className="font-data font-medium text-ink">{chain["allow-request-override"] ? "on" : "off"}</b></span>
          <span>audit <b className="font-data font-medium text-ink">{String(chain["audit-sample-rate"] ?? "1.0")}</b></span>
          <span className="rounded-full border border-hairline bg-white px-2.5 py-0.5 text-[11px] text-ink-faint">
            set in gateway config
          </span>
        </div>

        {/* the legend */}
        <div className="mx-auto mt-3 flex w-fit items-center gap-5 text-xs text-ink-soft">
          <span className="flex items-center gap-1.5">
            <span aria-hidden className="size-4 rounded-[5px] bg-primary" />enforce — can block</span>
          <span className="flex items-center gap-1.5">
            <span aria-hidden className="size-4 rounded-[5px] border-[1.5px] border-primary bg-white" />monitor — logs only</span>
          <span className="flex items-center gap-1.5">
            <span aria-hidden className="size-4 rounded-[5px] border-[1.5px] border-dashed border-[#dfe2ea] bg-white" />disabled — stepped aside</span>
        </div>
      </div>

      {/* ── the flow column ── */}
      <div className="mt-8 flex flex-col items-center">
        <Moment title="Request arrives" sub="authenticated · resolved — the chain begins" />

        <PhaseLabel>Before the model</PhaseLabel>
        <Thread />
        {request.map((r, i) => (
          <span key={r.name} className="contents">
            {i > 0 && <Thread dashed={!request[i - 1].v.enabled || !r.v.enabled} />}
            <GateCard name={r.name} v={r.v} />
          </span>
        ))}

        <Thread big dashed={request.length > 0 && !request[request.length - 1].v.enabled} />
        <div className="[perspective:1100px]">
          <div data-testid="model-marker"
            className="w-[470px] max-w-[86vw] rounded-[18px] border border-[#dbe6fd] px-6 py-5 text-center [transform:rotateX(3deg)] [transform-style:preserve-3d]"
            style={{ background: "linear-gradient(120deg,#f0f6ff,#eef3fe)",
              boxShadow: "0 2px 4px rgb(20 24 60/.05), 0 24px 44px -20px rgb(60 90 210/.4)" }}>
            <div className="text-[15px] font-bold text-ink">The model call</div>
            <div className="mx-auto mt-1 max-w-[400px] text-xs leading-relaxed text-ink-soft">
              Routing picks inside the key's allow-set · the fallback ladder stands by ·
              the response returns through the gates below.
            </div>
          </div>
        </div>
        <Thread big dashed={response.length > 0 && !response[0].v.enabled} />

        <PhaseLabel>After the model</PhaseLabel>
        <Thread small />
        {response.map((r, i) => (
          <span key={r.name} className="contents">
            {i > 0 && <Thread dashed={!response[i - 1].v.enabled || !r.v.enabled} />}
            <GateCard name={r.name} v={r.v} />
          </span>
        ))}

        <Thread big />
        <Moment title="Response returns" sub="verdicts sampled to the audit log · counted in metrics" />
      </div>
    </div>
  );
}

/* ── the flow's pieces ────────────────────────────────────────────────────── */

function Moment({ title, sub }: { title: string; sub: string }) {
  return (
    <div className="w-[440px] max-w-[80vw] rounded-2xl border border-[#dbe6fd] bg-primary-wash px-5 py-4 text-center">
      <div className="text-sm font-bold text-primary-deep">{title}</div>
      <small className="mt-0.5 block text-[11.5px] text-ink-soft">{sub}</small>
    </div>
  );
}

function PhaseLabel({ children }: { children: React.ReactNode }) {
  return (
    <div data-testid="phase-label"
      className="my-1.5 text-[10.5px] font-semibold uppercase tracking-[0.12em] text-ink-faint">
      {children}
    </div>
  );
}

function Thread({ big, small, dashed }: { big?: boolean; small?: boolean; dashed?: boolean }) {
  return (
    <span aria-hidden data-testid={dashed ? "thread-dashed" : "thread"}
      className={cn("w-0.5 rounded-full", big ? "h-[38px]" : small ? "h-2" : "h-6")}
      style={dashed
        ? { background: "repeating-linear-gradient(180deg,#dfe2ea 0 3px,transparent 3px 8px)" }
        : { background: "var(--color-blue-soft)" }} />
  );
}

/** The 3D gate card — NO toggles, no inputs; provenance + the live truth only. */
function GateCard({ name, v }: { name: string; v: RuleValue }) {
  const ghost = !v.enabled;
  const params = Object.entries(v)
    .filter(([k]) => !["enabled", "mode", "stage", "order"].includes(k));
  return (
    <div className="[perspective:1100px]">
      <div data-testid="gate-card" data-rule={name} data-ghost={ghost || undefined}
        className={cn(
          "group relative w-[440px] max-w-[86vw] rounded-[14px] transition-[transform,box-shadow] duration-(--duration-moment) ease-(--ease-out)",
          "[transform-style:preserve-3d] [transform:rotateX(3deg)]",
          !ghost && "hover:[transform:rotateX(0deg)_translateY(-4px)]",
          ghost && "scale-[.965] opacity-55")}
        style={{
          boxShadow: ghost
            ? "0 6px 16px -12px rgb(40 50 120/.18)"
            : "0 1px 1px rgb(20 24 60/.04), 0 7px 12px -6px rgb(40 50 120/.18), 0 20px 30px -14px rgb(40 50 120/.24), 0 40px 56px -30px rgb(40 50 120/.22)",
        }}>
        {/* the back slab (the 3D depth) */}
        <span aria-hidden className="absolute inset-0 -z-10 rounded-[14px] [transform:translateZ(-12px)]"
          style={{ background: ghost ? "#eef0f4" : "linear-gradient(180deg,#eaedf3,#dde1ea)" }} />
        {ghost && (
          <span className="absolute -top-2.5 right-4 z-10 rounded-xl border border-dashed border-[#dfe2ea] bg-white px-2 py-0.5 text-[9.5px] font-semibold text-ink-faint">
            skipped
          </span>
        )}
        <div className={cn("relative overflow-hidden rounded-[14px] border bg-white px-5 pb-4 pt-4",
          ghost ? "border-dashed border-hairline bg-white/90" : "border-hairline")}>
          {/* the sheen */}
          <span aria-hidden className="pointer-events-none absolute inset-x-0 top-0 h-1/3 rounded-t-[14px] bg-gradient-to-b from-white/60 to-transparent" />
          <div className="relative flex items-center gap-2">
            <span aria-hidden className={cn("size-2 flex-none rounded-full",
              ghost ? "bg-[#dfe2ea]"
                : v.mode === "enforce" ? "bg-primary" : "bg-white shadow-[inset_0_0_0_1.5px_var(--color-primary)]")} />
            <span className={cn("font-data text-[13px] font-semibold", ghost ? "text-ink-soft" : "text-ink")}>{name}</span>
            {ghost
              ? <><span className="rounded-full bg-[#f2f3f6] px-2 py-0.5 text-[10px] font-medium text-ink-faint">disabled</span>
                  <span className="rounded-full border border-[var(--color-blue-soft)] bg-white px-2 py-0.5 text-[10px] font-semibold text-primary-deep">{v.mode}</span></>
              : <span className={cn("rounded-full px-2 py-0.5 text-[10px] font-semibold tracking-[0.02em]",
                  v.mode === "enforce" ? "bg-primary text-white"
                    : "border border-[var(--color-blue-soft)] bg-white text-primary-deep")}>{v.mode}</span>}
            <span className="ml-auto text-[10px] text-ink-faint">gateway config</span>
          </div>
          <div className="relative mt-2.5 text-[13px] leading-snug text-ink">
            <span className="mb-0.5 block text-[9.5px] font-semibold uppercase tracking-[0.09em] text-ink-faint">
              {ghost ? "would guard against" : "guards against"}
            </span>
            {GUARDS[name] ?? <>a class of unwanted request.</>}
          </div>
          {params.length > 0 && (
            <div className="relative mt-2 font-data text-[11px] text-ink-faint">
              {params.map(([k, val]) => `${k}: ${fmtParam(val)}`).join(" · ")}
            </div>
          )}
          {!ghost && (
            <div className="relative mt-2.5 border-t border-hairline pt-2 text-[11.5px] text-ink-soft">
              {v.mode === "enforce"
                ? <>on violation: <b className="font-semibold text-primary-deep">blocked</b></>
                : <>on match: <b className="font-semibold text-primary-deep">logged &amp; counted</b> — flow continues</>}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}

function fmtParam(v: unknown): string {
  if (v == null) return "—";
  if (Array.isArray(v)) return v.length === 0 ? "[] — empty" : v.join("·");
  return String(v);
}
