import { Link } from "react-router-dom";
import { Lock } from "lucide-react";
import { cn } from "@/lib/utils";

/**
 * Slice 1a — the drill breadcrumb. Crumbs come from the route params, so back-nav and deep-links
 * work. The ROOT crumb carries a lock glyph for a scoped admin ({@code locked}) — the cosmetic
 * half of M-CROSS-ORG-ISOLATION: a TENANT_ADMIN's root is their org (no Organizations link above),
 * a WORKSPACE_ADMIN's root is their app. The real half is the endpoint's org/membership gate.
 */
export interface Crumb {
  label: string;
  to?: string;        // absent ⇒ current page (not a link)
  locked?: boolean;   // the role-scoped root: show the lock, never a link above it
}

export function Breadcrumbs({ crumbs }: { crumbs: Crumb[] }) {
  return (
    <nav aria-label="Breadcrumb" className="mb-3.5 flex flex-wrap items-center gap-1.5 text-[12.5px]">
      {crumbs.map((c, i) => {
        const last = i === crumbs.length - 1;
        return (
          <span key={i} className="flex items-center gap-1.5">
            {i > 0 && <span aria-hidden className="text-ink-faint/60">›</span>}
            {c.to && !last ? (
              <Link to={c.to} className="rounded px-1 py-0.5 text-primary-deep hover:bg-primary-wash">{c.label}</Link>
            ) : (
              <span className={cn("px-1 py-0.5", last ? "font-medium text-ink" : "text-ink-soft")}>{c.label}</span>
            )}
            {c.locked && (
              <span title="your root - you can't navigate above your own scope"
                className="inline-flex items-center gap-1 rounded-full border border-dashed border-hairline px-2 py-0.5 text-[10px] text-ink-faint"
                data-testid="root-lock">
                <Lock aria-hidden className="size-2.5" /> your root
              </span>
            )}
          </span>
        );
      })}
    </nav>
  );
}
