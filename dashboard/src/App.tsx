import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AuthProvider, useAuth } from "@/auth/AuthContext";
import { NAV_SECTIONS, homePath } from "@/shell/nav";
import AppShell from "@/shell/AppShell";
import PlaceholderPage from "@/shell/PlaceholderPage";
import Login from "@/pages/Login";
import Providers from "@/pages/connect/Providers";
import Models from "@/pages/connect/Models";
import ModelCatalog from "@/pages/connect/ModelCatalog";
import Playground from "@/pages/connect/Playground";
import Keys from "@/pages/connect/Keys";
import Import from "@/pages/connect/Import";
import ControlRouting from "@/pages/control/Routing";
import ControlGuardrails from "@/pages/control/Guardrails";
import ControlBudgets from "@/pages/control/Budgets";
import ControlCache from "@/pages/control/Cache";
import ControlRetention from "@/pages/control/Retention";
import Requests from "@/pages/observe/Requests";
import Overview from "@/pages/observe/Overview";
import Analytics from "@/pages/observe/Analytics";
import BudgetUsage from "@/pages/observe/BudgetUsage";
import Learning from "@/pages/observe/Learning";
import BeliefState from "@/pages/observe/BeliefState";
import Convergence from "@/pages/observe/Convergence";
import GuardrailHealth from "@/pages/observe/GuardrailHealth";
import AdminHierarchyHome from "@/pages/admin/hierarchy/AdminHierarchyHome";
import OrganizationsRoster from "@/pages/admin/hierarchy/OrganizationsRoster";
import AppsList from "@/pages/admin/hierarchy/AppsList";
import UsersList from "@/pages/admin/hierarchy/UsersList";
import KeysLeaf from "@/pages/admin/hierarchy/KeysLeaf";
import ScopeTree from "@/pages/admin/hierarchy/ScopeTree";
import OnboardPeople from "@/pages/admin/OnboardPeople";

/** Real pages by path. Exported for the M-NAV-NO-DEAD-ITEMS pin: every nav path must resolve here —
 *  a nav item without a page is a lying control, and the pin makes that structural (the Placeholder
 *  fallback below stays as defense-in-depth, but the pin ensures it never renders for a nav item). */
export const PAGES: Record<string, React.ComponentType> = {
  "/connect/providers": Providers,
  "/connect/models": Models,
  "/connect/catalog": ModelCatalog,
  "/connect/playground": Playground,
  "/connect/keys": Keys,
  "/connect/import": Import,
  "/control/routing": ControlRouting,
  "/control/guardrails": ControlGuardrails,
  "/control/budgets": ControlBudgets,
  "/control/cache": ControlCache,
  "/control/retention": ControlRetention,
  "/observe/requests": Requests,
  "/observe/overview": Overview,
  "/observe/analytics": Analytics,
  "/observe/budget-usage": BudgetUsage,
  "/observe/learning": Learning,
  "/observe/belief": BeliefState,
  "/observe/convergence": Convergence,
  "/observe/guardrail-health": GuardrailHealth,
  // Slice 1a — /admin-area resolves the role-scoped root; the drill levels are explicit nested
  // routes (below), outside the NAV loop, so breadcrumbs + deep-linking work.
  "/admin-area": AdminHierarchyHome,
  "/admin-area/scopes": ScopeTree,
  "/admin-area/onboard": OnboardPeople,
};

/**
 * The route tree: /login is the only anonymous route; everything else lives
 * inside the authenticated shell. Gating here is client-side convenience —
 * P1a's server-side scoping is the real boundary.
 */
function Routed() {
  const { status, me } = useAuth();

  if (status === "booting") {
    // A quiet boot: no spinner theater for a sub-second /me probe.
    return <div className="h-full bg-ground" aria-busy="true" />;
  }

  if (status === "anonymous") {
    return (
      <Routes>
        <Route path="/login" element={<Login />} />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    );
  }

  return (
    <Routes>
      <Route path="/login" element={<Navigate to={homePath(me!)} replace />} />
      <Route element={<AppShell />}>
        {NAV_SECTIONS.flatMap((s) => s.pages).map((p) => {
          const Page = PAGES[p.path] ?? PlaceholderPage;
          return <Route key={p.path} path={p.path} element={<Page />} />;
        })}
        {/* Slice 1a — the hierarchy drill's nested, deep-linkable levels (breadcrumbs read the
            params). Kept outside the NAV loop, which stays flat for every other section. */}
        <Route path="/admin-area/orgs" element={<OrganizationsRoster />} />
        <Route path="/admin-area/orgs/:orgId/apps" element={<AppsList />} />
        <Route path="/admin-area/orgs/:orgId/apps/:appId/users" element={<UsersList />} />
        {/* the Keys leaf serves BOTH parents — an app (standalone keys) and a user (attributed) */}
        <Route path="/admin-area/orgs/:orgId/apps/:appId/keys" element={<KeysLeaf />} />
        <Route path="/admin-area/orgs/:orgId/apps/:appId/users/:userId/keys" element={<KeysLeaf />} />
        <Route path="*" element={<Navigate to={homePath(me!)} replace />} />
      </Route>
    </Routes>
  );
}

/**
 * One QueryClient for the app (owned here so App is self-contained). retry:
 * false is deliberate — the fetch layer (lib/api.ts) turns failures into typed
 * ApiError and 401s into the login redirect; silent retries would mask both.
 * Reads are fresh-ish (10s); registry edits invalidate their queries explicitly.
 */
const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false, staleTime: 10_000 },
    mutations: { retry: false },
  },
});

export default function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <BrowserRouter>
        <AuthProvider>
          <Routed />
        </AuthProvider>
      </BrowserRouter>
    </QueryClientProvider>
  );
}
