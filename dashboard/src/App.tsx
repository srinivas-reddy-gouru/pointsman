import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AuthProvider, useAuth } from "@/auth/AuthContext";
import { NAV_SECTIONS, homePath } from "@/shell/nav";
import AppShell from "@/shell/AppShell";
import PlaceholderPage from "@/shell/PlaceholderPage";
import Login from "@/pages/Login";
import Providers from "@/pages/connect/Providers";
import Models from "@/pages/connect/Models";
import Keys from "@/pages/connect/Keys";
import Import from "@/pages/connect/Import";
import ControlRouting from "@/pages/control/Routing";
import ControlGuardrails from "@/pages/control/Guardrails";
import ControlBudgets from "@/pages/control/Budgets";
import ControlCache from "@/pages/control/Cache";
import Requests from "@/pages/observe/Requests";
import Overview from "@/pages/observe/Overview";
import Analytics from "@/pages/observe/Analytics";

/** Real pages by path; every other nav path falls through to the placeholder. */
const PAGES: Record<string, React.ComponentType> = {
  "/connect/providers": Providers,
  "/connect/models": Models,
  "/connect/keys": Keys,
  "/connect/import": Import,
  "/control/routing": ControlRouting,
  "/control/guardrails": ControlGuardrails,
  "/control/budgets": ControlBudgets,
  "/control/cache": ControlCache,
  "/observe/requests": Requests,
  "/observe/overview": Overview,
  "/observe/analytics": Analytics,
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
