import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AuthProvider, useAuth } from "@/auth/AuthContext";
import { NAV_SECTIONS, homePath } from "@/shell/nav";
import AppShell from "@/shell/AppShell";
import PlaceholderPage from "@/shell/PlaceholderPage";
import { PAGES } from "@/routes";
import Login from "@/pages/Login";
import OrganizationsRoster from "@/pages/admin/hierarchy/OrganizationsRoster";
import AppsList from "@/pages/admin/hierarchy/AppsList";
import UsersList from "@/pages/admin/hierarchy/UsersList";
import KeysLeaf from "@/pages/admin/hierarchy/KeysLeaf";
import ModelDefaults from "@/pages/control/ModelDefaults";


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
        <Route path="/admin-area/orgs/:orgId/model-defaults" element={<ModelDefaults />} />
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
