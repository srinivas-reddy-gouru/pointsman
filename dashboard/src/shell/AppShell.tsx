import { ConfigurationStateGuide } from "@/components/workspace/ConfigurationStateGuide";
import { SetupJourneyProvider, SetupJourneyStrip } from "@/components/workspace/SetupJourney";
import { useState } from "react";
import { Link, Outlet, useLocation, useNavigate } from "react-router-dom";
import { ErrorBoundary, PageFallback } from "@/components/ErrorBoundary";
import { ArrowUpRight, LogOut, Menu, Search, SlidersHorizontal } from "lucide-react";
import { navigationIcon } from "@/shell/pageIdentity";
import { WorkspaceTools } from "@/shell/WorkspaceTools";
import { useAuth } from "@/auth/AuthContext";
import { activeNavPath, visibleSections } from "@/shell/nav";
import { Wordmark } from "@/shell/Wordmark";
import { useTenantName } from "@/shell/useTenantName";
import { AuroraHairline } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogTitle, DialogDescription, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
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
  const [menuOpen, setMenuOpen] = useState(false);
  const [search, setSearch] = useState("");

  if (!me) return null; // router guards this; belt-and-braces

  // Longest match wins, so a deeper nav entry takes the highlight off its shallower ancestor
  // without costing that ancestor its own drill. See activeNavPath.
  const sections = visibleSections(me);
  const active = activeNavPath(pathname, sections.flatMap((s) => s.pages.map((p) => p.path)));

  async function onLogout() {
    await logout();
    navigate("/login", { replace: true });
  }

  const account = me;
  const currentSection = sections.find((s) => s.pages.some((p) => p.path === active));
  const currentPage = currentSection?.pages.find((p) => p.path === active);
  const label = currentPage ? (currentPage.labelFor?.(me) ?? currentPage.label) : "Dashboard";
  const matchingSections = sections.map((section) => ({ ...section,
    pages: section.pages.filter((page) =>
      `${section.label} ${page.labelFor?.(account) ?? page.label}`.toLowerCase().includes(search.trim().toLowerCase())),
  })).filter((section) => section.pages.length > 0);

  function navigation(mobile = false) {
    return <>
      <div className="relative mx-3 mb-5">
        <Search className="pointer-events-none absolute left-3 top-3 size-4 text-ink-faint" aria-hidden />
        <Input aria-label="Find a page" placeholder="Find a page..." value={search}
          onChange={(event) => setSearch(event.target.value)} className="pl-9" type="search" />
      </div>
      <nav aria-label={mobile ? "Mobile navigation" : "Primary"} className="flex-1 space-y-5 overflow-y-auto px-3 pb-6">
        {matchingSections.map((section) => <div key={section.key}>
          <div className="flex items-center gap-2 px-2 pb-1.5 text-[11px] font-medium uppercase tracking-[0.08em] text-ink-faint">
            <section.icon className="size-3.5" aria-hidden />{section.label}
          </div>
          <ul className="space-y-0.5">
            {section.pages.map((page) => { const Icon = navigationIcon(page.path); return <li key={page.path}>
              <Link to={page.path} aria-current={active === page.path ? "page" : undefined}
                onClick={() => { setMenuOpen(false); setSearch(""); }}
                className={cn("console-nav-link relative flex items-center gap-3 rounded-(--radius-control) px-3 py-2 text-sm transition-colors",
                  active === page.path ? "bg-primary-wash font-medium text-primary-deep nav-active-glow"
                    : "text-ink-soft hover:bg-surface hover:text-ink")}>
                <Icon className="size-4 shrink-0" strokeWidth={1.7} aria-hidden /><span>{page.labelFor?.(account) ?? page.label}</span>
              </Link>
            </li>; })}
          </ul>
        </div>)}
        {matchingSections.length === 0 && <p role="status" className="px-2 text-sm text-ink-soft">No pages match. Try a different name.</p>}
      </nav>
    </>;
  }

  return (
    <SetupJourneyProvider key={me.accountId} account={me.accountId}><div className="console-shell flex h-full">
      <a href="#main-content" className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-50 focus:rounded-lg focus:bg-ground focus:p-3">Skip to content</a>
      <aside className="console-sidebar hidden w-64 shrink-0 flex-col border-r border-hairline md:flex">
        <div className="console-brand px-5 pb-6 pt-7"><Wordmark name={tenant.name} pending={tenant.pending} /><p className="mt-2 pl-[34px] text-[10px] font-medium uppercase tracking-[0.16em] text-ink-faint">AI gateway console</p></div>
        {me.role === "ADMIN" && <Link to="/control/studio" className="studio-nav-launch mx-3 mb-5"><SlidersHorizontal className="size-4" aria-hidden /><span>Make config make sense</span><ArrowUpRight className="ml-auto size-3.5" aria-hidden /></Link>}
        {navigation()}
        <div className="console-footer border-t border-hairline px-5 py-4 text-[11px] leading-5 text-ink-faint">Understand the decision.<br /><span className="text-ink-soft">Stay in control.</span></div>
      </aside>

      {/* ── main column ── */}
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="console-topbar shrink-0 bg-ground">
          <div className="flex min-h-16 items-center justify-between gap-3 px-4 py-2 md:px-6">
            <div className="flex min-w-0 items-center gap-3">
              <Dialog open={menuOpen} onOpenChange={setMenuOpen}>
                <DialogTrigger asChild>
                  <Button variant="outline" size="sm" className="md:hidden" aria-label="Open navigation"><Menu aria-hidden /></Button>
                </DialogTrigger>
                <DialogContent className="flex max-w-sm flex-col p-4">
                  <DialogTitle className="pr-8">Navigation</DialogTitle>
                  <DialogDescription>Find a page in your dashboard.</DialogDescription>
                  {navigation(true)}
                </DialogContent>
              </Dialog>
              <div className="min-w-0 text-sm">
                <span className="hidden text-ink-faint sm:inline">{currentSection?.label ?? "Dashboard"} / </span>
                <span className="font-medium text-ink">{label}</span>
              </div>
            </div>
            <div className="flex shrink-0 items-center gap-2 sm:gap-4">
              <WorkspaceTools me={me} pathname={pathname} />
              <AccountBadge me={me} />
              <Button variant="ghost" size="sm" onClick={onLogout} aria-label="Log out">
                <LogOut aria-hidden /><span className="hidden sm:inline">Log out</span>
              </Button>
            </div>
          </div>
          {import.meta.env.DEV && import.meta.env.VITE_MOCK === "1" &&
            <p className="border-t border-hairline bg-primary-wash px-4 py-2 text-xs text-primary-deep md:px-6">Demo preview | Sample data, no live gateway connected.</p>}
          {/* the gradient as punctuation — the working page's entire aurora budget */}
          <AuroraHairline />
        </header>

        <main id="main-content" tabIndex={-1} className="console-main min-w-0 flex-1 overflow-auto p-4 sm:p-6 lg:p-8">
          <SetupJourneyStrip me={me} />
          <ConfigurationStateGuide key={pathname} pathname={pathname} />
          {/* the motion system: a route change is a quick fade + 4px settle,
              not an instant swap — the key remounts the page wrapper so
              animate-page-in replays per navigation (reduced-motion: instant).
              The PAGE-SEAM ERROR BOUNDARY rides the same key: a render crash
              degrades THIS page to a named fallback while the shell and nav
              stay alive, and navigating anywhere remounts a fresh boundary —
              the nav IS the retry. (Render-phase errors only — see
              components/ErrorBoundary for the scope-honesty note.) */}
          <div key={`${me.accountId}:${pathname}`} className="workspace-page mx-auto max-w-[1480px] animate-page-in" data-workspace={currentSection?.key}>
            <ErrorBoundary fallback={(caught) => <PageFallback caught={caught} pathname={pathname} />}>
              <Outlet />
            </ErrorBoundary>
          </div>
        </main>
      </div>
    </div></SetupJourneyProvider>
  );
}

function AccountBadge({ me }: { me: Me }) {
  const roleLabel =
    me.role === "ADMIN" ? "Admin" : me.role === "TENANT_ADMIN" ? "Org admin" : "Viewer";
  return (
    <div role="group" aria-label={`${me.username}, ${roleLabel}`} title={`${me.username} (${roleLabel})`} className="flex items-center gap-2.5 text-sm">
      <div
        aria-hidden
        className="flex size-7 items-center justify-center rounded-full bg-primary-wash font-medium text-primary-deep"
      >
        {me.username.slice(0, 1).toUpperCase()}
      </div>
      <div className="hidden max-w-40 truncate leading-tight sm:block">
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
