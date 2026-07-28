import { useState } from "react";
import { Switch } from "@/components/ui/switch";
import { Input } from "@/components/ui/input";
import { cn } from "@/lib/utils";
import type { ParamDescriptor } from "@/lib/control";

/**
 * UX-4b - the descriptor-driven param editor (layout authority:
 * design-prototypes/ux4-param-editor-prototype.html). Every control here is GENERATED from the
 * server's declaration: the shape picks the control, class `boot` removes all affordance
 * (read-only value + restart badge + the boot note), a secret renders state-not-value with a
 * write-only replace field, and clamp `unruled` discloses the undecided tenant story. A check
 * added tomorrow gets its editor without anyone touching this file - and a param this file has
 * never heard of renders correctly, because nothing in it is keyed by name.
 *
 * The editor NEVER adjudicates a value. It sends what you typed and renders exactly what the
 * server said - the rejection box carries the server's message verbatim, because the validator
 * and this editor share one source of truth and the server's word is the real one.
 */

/** One param save rejection, exactly as the server said it. */
export interface ParamRejection {
  param: string;
  message: string;
}

export default function ParamEditor({ descriptors, values, onCommit, rejection }: {
  descriptors: ParamDescriptor[];
  values: Record<string, unknown>;
  onCommit: (param: string, value: unknown) => void;
  rejection: ParamRejection | null;
}) {
  if (descriptors.length === 0) return null;
  const boots = descriptors.filter((d) => d.class === "boot");
  return (
    <div className="mt-3" data-testid="param-editor">
      <div className="mb-0.5 text-[10.5px] uppercase tracking-[0.04em] text-ink-faint">Settings</div>
      {descriptors.map((d) => (
        <ParamRow key={d.name} d={d} value={values[d.name]} onCommit={onCommit}
          rejection={rejection?.param === d.name ? rejection : null} />
      ))}
      {boots.length > 0 && (
        <div data-testid="boot-note"
          className="mt-2.5 rounded-(--radius-control) bg-surface px-3 py-2 text-[11.5px] leading-relaxed text-ink-soft">
          {boots.map((d) => d.name).join(" and ")} {boots.length === 1 ? "is" : "are"} read when
          the gateway boots, not on each request, so the server refuses a change here rather than
          storing one that would never take effect. Set in gateway config and restart.
        </div>
      )}
    </div>
  );
}

function ParamRow({ d, value, onCommit, rejection }: {
  d: ParamDescriptor; value: unknown;
  onCommit: (param: string, value: unknown) => void;
  rejection: ParamRejection | null;
}) {
  return (
    <div data-testid={`param-${d.name}`}
      className="grid grid-cols-[150px_1fr] items-start gap-3 border-t border-hairline py-2 first:border-t-0">
      <span className="pt-1 font-data text-[12px] text-ink-soft">{d.name}</span>
      <div className="flex flex-col gap-1.5">
        <ParamControl d={d} value={value} onCommit={onCommit} />
        {rejection && (
          <div data-testid="param-rejection"
            className="rounded-(--radius-control) bg-[#fcebeb] px-2.5 py-1.5 text-[11.5px] leading-relaxed text-[#791f1f]">
            <b className="font-medium">Not saved.</b> The server rejected this:{" "}
            <span className="font-data">{rejection.message}</span>. The previous value is still in
            effect.
          </div>
        )}
        {d.shape === "bounded_int" && d.min != null && d.max != null && (
          <span className="text-[11px] text-ink-faint">{d.min} to {d.max}.</span>
        )}
        {d.clamp === "unruled" && (
          <span data-testid="unruled-line" className="text-[11px] text-[#8a5300]">
            Global only. How this behaves per tenant has not been decided yet.
          </span>
        )}
      </div>
    </div>
  );
}

function Badge({ tone, children }: { tone: "lock" | "risk"; children: string }) {
  return (
    <span className={cn("rounded-[5px] px-1.5 py-px text-[9.5px]",
      tone === "lock" ? "bg-[#f2f0fb] text-[#4a3a9c]" : "bg-[#fbf0dc] text-[#8a5300]")}>
      {children}
    </span>
  );
}

function ParamControl({ d, value, onCommit }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
}) {
  // boot: zero affordance - the server refuses the write, so this surface never offers one
  if (d.class === "boot") {
    return (
      <span data-testid="boot-param" className="flex items-center gap-2 pt-1">
        <span className="font-data text-[12px] text-ink-faint">
          {value === undefined || value === null ? "set in gateway config" : fmtValue(value)}
        </span>
        <Badge tone="lock">restart required</Badge>
      </span>
    );
  }
  if (d.secret) return <SecretControl d={d} onCommit={onCommit} />;
  switch (d.shape) {
    case "bounded_int": return <IntControl d={d} value={value} onCommit={onCommit} />;
    case "enum": return <EnumControl d={d} value={value} onCommit={onCommit} />;
    case "string_set":
      return d.members && d.members.length > 0
        ? <MemberChips d={d} value={value} onCommit={onCommit} />
        : <FreeListControl d={d} value={value} onCommit={onCommit} />;
    case "bool":
      return <Switch checked={value === true} aria-label={d.name}
        onCheckedChange={(on) => onCommit(d.name, on)} />;
    case "url":
      return (
        <span className="flex items-center gap-2">
          <TextControl d={d} value={value} onCommit={onCommit} wide />
          <Badge tone="risk">outbound</Badge>
        </span>
      );
    case "string": return <TextControl d={d} value={value} onCommit={onCommit} wide />;
  }
}

/** Secrets are state-not-value: the server never sends one back, so there is nothing here to
 *  leak - you can see whether one is set, replace it, or remove it. Remove sends the explicit
 *  clear sentinel (JSON null) - required because an ABSENT secret param preserves the stored
 *  value on the server (a value the server never discloses cannot be deleted by omission). */
function SecretControl({ d, onCommit }: {
  d: ParamDescriptor; onCommit: (param: string, value: unknown) => void;
}) {
  const [text, setText] = useState("");
  const commit = () => {
    if (text.trim() !== "") { onCommit(d.name, text.trim()); setText(""); }
  };
  return (
    <span data-testid="secret-param" className="flex flex-wrap items-center gap-2">
      <span className="flex items-center gap-1.5 text-[11.5px] text-ink-soft">
        <span aria-hidden className={cn("size-[7px] rounded-full",
          d.present ? "bg-[#12855f]" : "bg-ink-faint/40")} />
        {d.present ? "set" : "not set"}
      </span>
      <Input value={text} type="text" onChange={(e) => setText(e.target.value)}
        onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
        placeholder={d.present ? "enter a new key to replace it" : "enter a key"}
        aria-label={`${d.name} (write-only)`} className="h-7 max-w-[260px] font-data text-xs" />
      <Badge tone="lock">write-only</Badge>
      {d.present && (
        <button type="button" onClick={() => onCommit(d.name, null)}
          aria-label={`remove ${d.name}`}
          className="text-[11px] text-ink-faint underline-offset-2 hover:text-[#791f1f] hover:underline">
          remove
        </button>
      )}
    </span>
  );
}

/** No local clamping: an out-of-range value is SENT, and the server's rejection renders
 *  verbatim - the editor never pre-adjudicates what the validator owns. */
function IntControl({ d, value, onCommit }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
}) {
  const initial = value === undefined || value === null ? "" : String(value);
  const [text, setText] = useState(initial);
  const commit = () => {
    if (text.trim() === "" || text === initial) return;
    const n = Number(text);
    onCommit(d.name, Number.isFinite(n) ? n : text);
  };
  return (
    <Input value={text} inputMode="numeric" onChange={(e) => setText(e.target.value)}
      onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
      placeholder="gateway default" aria-label={d.name}
      className="h-7 w-28 font-data text-xs" />
  );
}

function EnumControl({ d, value, onCommit }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
}) {
  const current = value === undefined || value === null ? null : String(value);
  return (
    <span className="inline-flex w-fit overflow-hidden rounded-lg border border-hairline"
      role="group" aria-label={d.name}>
      {(d.members ?? []).map((m) => {
        const active = current != null && m.toLowerCase() === current.toLowerCase();
        return (
          <button key={m} type="button" aria-pressed={active}
            onClick={() => onCommit(d.name, m)}
            className={cn("px-2.5 py-1 text-[11px] font-medium",
              active ? "bg-primary text-white" : "bg-white text-ink-soft hover:bg-surface")}>
            {m}
          </button>
        );
      })}
    </span>
  );
}

/** Members come from the SERVER's declaration - only these exist, and the editor offers no
 *  others, so a typo cannot reach the server. */
function MemberChips({ d, value, onCommit }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
}) {
  const selected = new Set((Array.isArray(value) ? value : [])
    .map((v) => String(v).toLowerCase()));
  return (
    <span className="flex flex-wrap items-center gap-1.5" role="group" aria-label={d.name}>
      {(d.members ?? []).map((m) => {
        const on = selected.has(m.toLowerCase());
        return (
          <button key={m} type="button" aria-pressed={on}
            onClick={() => {
              const next = (d.members ?? []).filter((x) =>
                x === m ? !on : selected.has(x.toLowerCase()));
              onCommit(d.name, next);
            }}
            className={cn("rounded-full px-2 py-0.5 font-data text-[10px] font-medium",
              on ? "bg-primary-wash text-primary-deep" : "bg-surface text-ink-faint")}>
            {m}
          </button>
        );
      })}
    </span>
  );
}

function FreeListControl({ d, value, onCommit }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
}) {
  const initial = Array.isArray(value) ? (value as unknown[]).join(", ") : "";
  const [text, setText] = useState(initial);
  const commit = () => {
    if (text === initial) return;
    onCommit(d.name, text.split(",").map((s) => s.trim()).filter(Boolean));
  };
  return (
    <Input value={text} onChange={(e) => setText(e.target.value)}
      onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
      placeholder="comma-separated" aria-label={d.name}
      className="h-7 max-w-[330px] font-data text-xs" />
  );
}

function TextControl({ d, value, onCommit, wide }: {
  d: ParamDescriptor; value: unknown; onCommit: (param: string, value: unknown) => void;
  wide?: boolean;
}) {
  const initial = value === undefined || value === null ? "" : String(value);
  const [text, setText] = useState(initial);
  const commit = () => {
    if (text !== initial && text.trim() !== "") onCommit(d.name, text.trim());
  };
  return (
    <Input value={text} onChange={(e) => setText(e.target.value)}
      onBlur={commit} onKeyDown={(e) => e.key === "Enter" && commit()}
      placeholder="gateway default" aria-label={d.name}
      className={cn("h-7 font-data text-xs", wide ? "max-w-[330px]" : "w-40")} />
  );
}

function fmtValue(v: unknown): string {
  if (Array.isArray(v)) return v.length === 0 ? "[] - empty" : v.join(", ");
  return String(v);
}
