import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { accounts, type Account } from "@/lib/accounts";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import {
  Dialog,
  DialogContent,
  DialogTitle,
  DialogDescription,
} from "@/components/ui/dialog";
export default function Accounts() {
  const { me } = useAuth();
  const qc = useQueryClient();
  const q = useQuery({
    queryKey: ["accounts"],
    queryFn: accounts.list,
    enabled: me?.role === "ADMIN",
  });
  const [search, setSearch] = useState("");
  const [edit, setEdit] = useState<{
    account: Account;
    action: "toggle" | "password";
  } | null>(null);
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  if (me?.role !== "ADMIN")
    return (
      <p role="alert">Account management requires a gateway administrator.</p>
    );
  const open = (account: Account, action: "toggle" | "password") => {
    setEdit({ account, action });
    setPassword("");
    setConfirm("");
    setError("");
    setNotice("");
  };
  const close = () => {
    if (!busy) {
      setEdit(null);
      setPassword("");
      setConfirm("");
      setError("");
    }
  };
  const validPassword =
    password.length >= 12 &&
    new TextEncoder().encode(password).length <= 72 &&
    password === confirm;
  async function save() {
    if (
      !edit ||
      busy ||
      q.isError ||
      (edit.action === "password" && !validPassword)
    )
      return;
    if (edit.action === "toggle" && edit.account.id === me?.accountId) return;
    setBusy(true);
    setError("");
    try {
      await accounts.update(
        edit.account.id,
        edit.action === "toggle"
          ? { enabled: !edit.account.enabled }
          : { password },
      );
      setPassword("");
      setConfirm("");
      setEdit(null);
      setNotice("Account updated. Refreshing the inventory.");
      await qc.invalidateQueries({ queryKey: ["accounts"] });
    } catch (e) {
      setError(
        e instanceof Error
          ? e.message
          : "Update failed; refresh before retrying.",
      );
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="accounts">Login accounts</PageTitle>
        <p className="text-sm text-ink-soft">
          Manage people who sign in to this console. These are separate from
          application users and API keys.
        </p>
      </header>
      <div className="collection-toolbar flex flex-wrap items-end gap-3">
        <label className="text-xs">
          Find account
          <input
            className="studio-select mt-2 block"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
        </label>
        <Button asChild>
          <Link to="/admin-area/onboard">Create accounts</Link>
        </Button>
        <Button variant="outline" onClick={() => void q.refetch()}>
          Refresh
        </Button>
      </div>
      {notice && <p role="status">{notice}</p>}
      {q.isLoading && <QueryLoading label="Reading accounts..." />}
      {q.isError && (
        <QueryProblem
          title="Could not load accounts"
          stale={!!q.data}
          onRetry={() => void q.refetch()}
        />
      )}
      {q.data && (
        <div className="data-surface overflow-x-auto">
          <table className="console-table w-full text-left text-sm">
            <thead>
              <tr>
                <th>Account</th>
                <th>Role / organization</th>
                <th>Status</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {q.data
                .filter((a) =>
                  `${a.username} ${a.id}`
                    .toLowerCase()
                    .includes(search.toLowerCase()),
                )
                .map((a) => (
                  <tr key={a.id}>
                    <td>
                      {a.username}
                      {a.id === me.accountId && (
                        <span className="ml-2 text-xs text-ink-faint">You</span>
                      )}
                      <code className="block text-xs">{a.id}</code>
                    </td>
                    <td>
                      {a.role}
                      <span className="block text-xs">
                        {a.org_id === null
                          ? "Platform"
                          : (a.org_id ?? "Scope not reported")}
                      </span>
                    </td>
                    <td>{a.enabled ? "Enabled" : "Disabled"}</td>
                    <td>
                      <div className="flex flex-wrap gap-2">
                        <Button
                          size="sm"
                          variant="outline"
                          disabled={q.isError || a.id === me.accountId}
                          onClick={() => open(a, "toggle")}
                        >
                          {a.enabled ? "Disable" : "Enable"}
                        </Button>
                        <Button
                          size="sm"
                          variant="outline"
                          disabled={q.isError}
                          onClick={() => open(a, "password")}
                        >
                          Change password
                        </Button>
                      </div>
                    </td>
                  </tr>
                ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="text-xs text-ink-faint">
        Disable blocks future authentication and invalidates owned personal-key
        access. It is not deletion. Roles are assigned at creation; scope grants
        are managed in Scope tree.
      </p>
      <Dialog
        open={!!edit}
        onOpenChange={(o) => {
          if (!o) close();
        }}
      >
        <DialogContent>
          <DialogTitle>
            {edit?.action === "password"
              ? "Change password"
              : edit?.account.enabled
                ? "Disable account"
                : "Enable account"}
          </DialogTitle>
          <DialogDescription>
            {edit?.account.username}. This sends a real account update. Server
            authorization remains authoritative.
          </DialogDescription>
          {edit?.action === "password" ? (
            <>
              <label className="text-sm">
                New password
                <input
                  type="password"
                  autoComplete="new-password"
                  className="studio-select mt-2 block w-full"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                />
              </label>
              <label className="text-sm">
                Confirm password
                <input
                  type="password"
                  autoComplete="new-password"
                  className="studio-select mt-2 block w-full"
                  value={confirm}
                  onChange={(e) => setConfirm(e.target.value)}
                />
              </label>
              <p className="text-xs">
                At least 12 characters, at most 72 UTF-8 bytes. No email or
                forced-change flow is sent. Arrange secure delivery yourself.
              </p>
            </>
          ) : (
            <p className="text-sm">
              {edit?.account.enabled
                ? "The account and its personal keys will lose access. The server refuses self-disable and disabling the last global administrator."
                : "The account can authenticate again; other scope and key restrictions still apply."}
            </p>
          )}
          {error && (
            <p role="alert" className="text-danger">
              {error}
            </p>
          )}
          <div className="flex gap-2">
            <Button variant="outline" disabled={busy} onClick={close}>
              Cancel
            </Button>
            <Button
              disabled={
                busy ||
                q.isError ||
                (edit?.action === "password" && !validPassword)
              }
              onClick={() => void save()}
            >
              {busy ? "Saving..." : "Confirm update"}
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
