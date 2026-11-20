import { clearTransientSelections } from "@/lib/usePersistedState";
import { useQueryClient } from "@tanstack/react-query";
import { createContext, useCallback, useContext, useEffect, useMemo, useState } from "react";
import { auth, type Me, ApiError } from "@/lib/api";

/**
 * The auth store: boots ONCE from GET /admin/auth/me, holds the current
 * account (username, org role, orgId, workspace memberships), and gates the
 * app — unauthenticated renders the login screen.
 *
 * UI gating here is COSMETIC. The real boundary is P1a's server-side scoping
 * (WorkspaceScope + @PreAuthorize); nothing in this file is a security check.
 */

type AuthState =
  | { status: "booting"; me: null }
  | { status: "anonymous"; me: null }
  | { status: "authenticated"; me: Me };

type AuthContextValue = AuthState & {
  login: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
};

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const qc=useQueryClient();
  const [state, setState] = useState<AuthState>({ status: "booting", me: null });

  useEffect(() => {
    let cancelled = false;
    clearTransientSelections();
    auth
      .me()
      .then((me) => !cancelled && setState({ status: "authenticated", me }))
      .catch(() => !cancelled && setState({ status: "anonymous", me: null }));
    return () => {
      cancelled = true;
    };
  }, []);

  const login = useCallback(async (username: string, password: string) => {
    // Login failure (opaque 401) propagates as ApiError to the form.
    const me = await auth.login(username, password);
    await qc.cancelQueries(); qc.clear(); clearTransientSelections();
    setState({ status: "authenticated", me });
  }, [qc]);

  const logout = useCallback(async () => {
    try {
      await auth.logout();
    } catch (e) {
      // A 401/expired session on logout still means "you're signed out".
      if (!(e instanceof ApiError)) throw e;
    }
    await qc.cancelQueries(); qc.clear(); clearTransientSelections();
    setState({ status: "anonymous", me: null });
  }, [qc]);

  const value = useMemo<AuthContextValue>(
    () => ({ ...state, login, logout }),
    [state, login, logout]
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth must be used inside <AuthProvider>");
  return ctx;
}
