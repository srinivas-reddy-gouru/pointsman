import { cn } from "@/lib/utils";

/**
 * The Learning surfaces' disclosure-banner primitive (P6a introduced it; P6c reuses it). Each page
 * composes its own banner ROW — the copy is page content — but the visual vocabulary is one:
 * warn = sampled (counts are estimates), danger = data loss (drops), mute = a by-design behavior
 * worth knowing (async rewards, orphan discards).
 */
export function Banner({ tone, icon, children }: {
  tone: "warn" | "danger" | "mute";
  icon: React.ReactNode;
  children: React.ReactNode;
}) {
  const cls = tone === "warn" ? "bg-warn/12 text-[#9a6516]"
    : tone === "danger" ? "bg-danger/10 text-danger"
    : "bg-surface text-ink-soft";
  return (
    <span className={cn("inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1 text-[12px] font-medium", cls)}>
      {icon}{children}
    </span>
  );
}
