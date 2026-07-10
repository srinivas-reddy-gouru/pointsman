import { useLocation } from "react-router-dom";
import { AuroraWash } from "@/components/AuroraWash";
import { NAV_SECTIONS } from "@/shell/nav";

/**
 * Empty-state placeholder for every P2+ page. An empty screen is an
 * invitation to act — and (density rule) an empty state is a MOMENT, so it
 * gets the pale wash, not a grey box.
 */
export default function PlaceholderPage() {
  const { pathname } = useLocation();
  const page = NAV_SECTIONS.flatMap((s) => s.pages).find((p) => p.path === pathname);
  const section = NAV_SECTIONS.find((s) => s.pages.some((p) => p.path === pathname));

  return (
    <AuroraWash className="flex min-h-[60vh] items-center justify-center rounded-(--radius-card) border border-hairline">
      <div className="max-w-md px-8 py-16 text-center">
        {section && (
          <div className="mb-3 text-[11px] font-medium uppercase tracking-[0.08em] text-ink-faint">
            {section.label}
          </div>
        )}
        <h1 className="text-2xl font-semibold tracking-tight text-ink">
          {page?.label ?? "Coming soon"}
        </h1>
        <p className="mt-2 text-sm leading-relaxed text-ink-soft">
          This page arrives in a later phase. The shell, sign-in, and session
          plumbing underneath it are already live.
        </p>
      </div>
    </AuroraWash>
  );
}
