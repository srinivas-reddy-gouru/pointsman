import { useState } from "react";
import { useAuth } from "@/auth/AuthContext";
import { AuroraWash } from "@/components/AuroraWash";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Wordmark } from "@/shell/Wordmark";

/**
 * The login MOMENT (density rule, low end): full-bleed aurora, one card,
 * one blue button. P1a returns ONE opaque 401 for every failure mode (wrong
 * password, unknown user, disabled, throttle-locked) — so this form shows
 * one message and never tries to distinguish.
 */
export default function Login() {
  const { login } = useAuth();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);

  async function onSubmit(e: React.FormEvent) {
    e.preventDefault();
    // Empty fields fail like any wrong credential — the button never sits
    // disabled/washed-out: the single CTA rests at full primary blue.
    if (!username || !password) {
      setFailed(true);
      return;
    }
    setBusy(true);
    setFailed(false);
    try {
      await login(username, password);
      // success: AuthContext flips to authenticated and the router mounts the shell
    } catch {
      setFailed(true);
      setBusy(false);
    }
  }

  return (
    <AuroraWash className="flex min-h-full items-center justify-center p-6">
      {/* optical center: true center reads low on a moment screen — lift slightly */}
      <div className="w-full max-w-sm -translate-y-8">
        <div className="mb-10 flex justify-center">
          <Wordmark />
        </div>

        <div className="rounded-(--radius-card) border border-white/60 bg-white/75 p-8 shadow-(--shadow-pop) backdrop-blur-xl">
          <h1 className="text-2xl font-semibold tracking-tight text-ink">Sign in</h1>
          <p className="mt-1 text-sm text-ink-soft">Your gateway's control plane.</p>

          <form onSubmit={onSubmit} className="mt-6 space-y-4" noValidate>
            <div className="space-y-1.5">
              <Label htmlFor="username">Username</Label>
              <Input
                id="username"
                autoComplete="username"
                autoFocus
                value={username}
                onChange={(e) => setUsername(e.target.value)}
                disabled={busy}
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="password">Password</Label>
              <Input
                id="password"
                type="password"
                autoComplete="current-password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                disabled={busy}
              />
            </div>

            {failed && (
              <p role="alert" className="text-sm text-danger">
                That didn't work - check your username and password.
              </p>
            )}

            <Button type="submit" className="w-full" disabled={busy}>
              {busy ? "Signing in..." : "Sign in"}
            </Button>
          </form>
        </div>

        <p className="mt-6 text-center text-xs text-ink-faint">
          Self-hosted · your keys and data stay yours
        </p>
      </div>
    </AuroraWash>
  );
}
