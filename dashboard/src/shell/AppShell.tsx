import { NavLink, Outlet, useLocation, useNavigate } from "react-router-dom";
import { ErrorBoundary, PageFallback } from "@/components/ErrorBoundary";
import { LogOut } from "lucide-react";
import { useAuth } from "@/auth/AuthContext";
import { activeNavPath, visibleSections } from "@/shell/nav";
import { Wordmark } from "@/shell/Wordmark";
import { useTenantName } from "@/shell/useTenantName";
import { AuroraHairline } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import type { Me } from "@/lib/api";

/**
 * The authenticated shell — WORKING treatment (density rule, high end):
 * white room, hairline dividers, the gradient reduced to punctuation (the
 * header hairline + the active nav item's glow). The one blue marks the
 * active route. Role-aware nav is cosmetic; the server is the gate.
 */
export default function AppShell() {
  const { me, logout } = useAuth();
  const { pathname } = useLocation();
  const navigate = useNavigate();
  // Before the early return: hooks cannot be called conditionally, and the hook handles a null me.
  const tenant = useTenantName();

  if (!me) return null; // router guards this; belt-and-braces

  // Longest match wins, so a deeper nav entry takes the highlight off its shallower ancestor
  // without costing that ancestor its own drill. See activeNavPath.
  const sections = visibleSections(me);
  const active = activeNavPath(pathname, sections.flatMap((s) => s.pages.map((p) => p.path)));

  async function onLogout() {
    await logout();
    navigate("/login", { replace: true });
  }

  return (
    <div className="flex h-full">
      {/* ── sidebar ── */}
      <aside className="flex w-60 shrink-0 flex-col border-r border-hairline bg-surface/60">
        <div className="px-5 pb-4 pt-5">
          <Wordmark name={tenant.name} pending={tenant.pending} />
        </div>

        <nav aria-label="Primary" className="flex-1 space-y-6 overflow-y-auto px-3 pb-6">
          {sections.map((section) => (
            <div key={section.key}>
              <div className="flex items-center gap-2 px-2 pb-1.5 text-[11px] font-medium uppercase tracking-[0.08em] text-ink-faint">
                <section.icon className="size-3.5" aria-hidden />
                {section.label}
              </div>
              <ul className="space-y-0.5">
                {section.pages.map((page) => (
                  <li key={page.path}>
                    <NavLink
                      to={page.path}
                      aria-current={active === page.path ? "page" : undefined}
                      className={cn(
                        "relative block rounded-(--radius-control) px-3 py-1.5 text-sm transition-colors",
                        active === page.path
                          ? "bg-primary-wash font-medium text-primary-deep nav-active-glow"
                          : "text-ink-soft hover:bg-surface hover:text-ink",
                      )}
                    >
                      {page.labelFor ? page.labelFor(me) : page.label}
                    </NavLink>
                  </li>
                ))}
              </ul>
            </div>
          ))}
        </nav>
      </aside>

      {/* ── main column ── */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="shrink-0 bg-ground">
          <div className="flex h-14 items-center justify-between px-6">
            <div />
            <div className="flex items-center gap-4">
              <AccountBadge me={me} />
              <Button variant="ghost" size="sm" onClick={onLogout}>
                <LogOut aria-hidden />
                Log out
              </Button>
            </div>
          </div>
          {/* the gradient as punctuation — the working page's entire aurora budget */}
          <AuroraHairline />
        </header>

        <main className="min-w-0 flex-1 overflow-y-auto bg-ground p-8">
          {/* the motion system: a route change is a quick fade + 4px settle,
              not an instant swap — the key remounts the page wrapper so
              animate-page-in replays per navigation (reduced-motion: instant).
              The PAGE-SEAM ERROR BOUNDARY rides the same key: a render crash
              degrades THIS page to a named fallback while the shell and nav
              stay alive, and navigating anywhere remounts a fresh boundary —
              the nav IS the retry. (Render-phase errors only — see
              components/ErrorBoundary for the scope-honesty note.) */}
          <div key={pathname} className="animate-page-in">
            <ErrorBoundary fallback={(caught) => <PageFallback caught={caught} pathname={pathname} />}>
              <Outlet />
            </ErrorBoundary>
          </div>
        </main>
      </div>
    </div>
  );
}

function AccountBadge({ me }: { me: Me }) {
  const roleLabel =
    me.role === "ADMIN" ? "Admin" : me.role === "TENANT_ADMIN" ? "Org admin" : "Viewer";
  return (
    <div className="flex items-center gap-2.5 text-sm">
      <div
        aria-hidden
        className="flex size-7 items-center justify-center rounded-full bg-primary-wash font-medium text-primary-deep"
      >
        {me.username.slice(0, 1).toUpperCase()}
      </div>
      <div className="leading-tight">
        <div className="font-medium text-ink">{me.username}</div>
        <div className="text-xs text-ink-faint">
          {roleLabel}
          {me.orgId && (
            <>
              {" | "}
              <span className="font-data">{me.orgId.slice(0, 8)}</span>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
