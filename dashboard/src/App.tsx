import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { AuthProvider, useAuth } from "@/auth/AuthContext";
import { NAV_SECTIONS, homePath } from "@/shell/nav";
import AppShell from "@/shell/AppShell";
import PlaceholderPage from "@/shell/PlaceholderPage";
import Login from "@/pages/Login";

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
        {NAV_SECTIONS.flatMap((s) => s.pages).map((p) => (
          <Route key={p.path} path={p.path} element={<PlaceholderPage />} />
        ))}
        <Route path="*" element={<Navigate to={homePath(me!)} replace />} />
      </Route>
    </Routes>
  );
}

export default function App() {
  return (
    <BrowserRouter>
      <AuthProvider>
        <Routed />
      </AuthProvider>
    </BrowserRouter>
  );
}
