import { useServerCollection } from "@/lib/useRegistryPage";
import { CollectionBrowser } from "@/components/workspace/CollectionBrowser";
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useSearchParams } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { type WorkspaceRole } from "@/lib/api";
import { memberships } from "@/lib/memberships";
import { hierarchy } from "@/lib/hierarchy";
import { Button } from "@/components/ui/button";
import { PageTitle } from "@/components/workspace/PageTitle";
import { QueryProblem } from "@/components/observe/QueryStatus";
export default function Memberships() {
  const { me } = useAuth();
  const [params] = useSearchParams();
  const [input, setInput] = useState(params.get("app") ?? "");
  const [app, setApp] = useState(params.get("app") ?? "");
  const collection = useServerCollection(["memberships", app, me?.accountId], (page, size, search) => memberships.page(app, page, size, search), !!app);
  const q = collection.query;
  const workspace = useQuery({
    queryKey: ["membership-app", app, me?.accountId],
    queryFn: () => hierarchy.app(app),
    enabled: !!app,
  });
  const manage =
    !!workspace.data &&
    (me?.role === "ADMIN" ||
      (me?.role === "TENANT_ADMIN" && me.orgId === workspace.data.org_id) ||
      me?.workspaces.some(
        (w) => w.workspaceId === app && w.role === "WORKSPACE_ADMIN",
      ));
  const [account, setAccount] = useState("");
  const [role, setRole] = useState<WorkspaceRole>("MEMBER");
  const [review, setReview] = useState<{
    account: string;
    role: WorkspaceRole;
    remove: boolean;
  } | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const verified =
    q.isSuccess && !q.isError && !collection.pending && workspace.isSuccess && !workspace.isError;
  async function apply() {
    if (!review || busy || !manage || !verified) return;
    setBusy(true);
    setError("");
    try {
      if (review.remove) await memberships.remove(app, review.account);
      else await memberships.add(app, review.account, review.role);
      setReview(null);
      setAccount("");
      setNotice("Membership updated.");
      await q.refetch();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Update failed");
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="space-y-6">
      <header>
        <PageTitle page="members">Workspace members</PageTitle>
        <p className="text-sm text-ink-soft">
          Grant access to one application workspace. Memberships are separate
          from scope grants and application users.
        </p>
      </header>
      <form
        className="collection-toolbar flex flex-wrap gap-3 items-end"
        onSubmit={(e) => {
          e.preventDefault();
          setApp(input.trim());
          setReview(null);
          setError("");
          setNotice("");
        }}
      >
        <label className="text-xs">
          Workspace ID
          <input
            className="studio-select mt-2 block"
            value={input}
            disabled={busy}
            onChange={(e) => setInput(e.target.value)}
          />
        </label>
        <Button disabled={!input.trim() || busy}>Open workspace</Button>
      </form>
      {workspace.data && (
        <h2 className="text-lg font-semibold">{workspace.data.name}</h2>
      )}
      {(q.isError || workspace.isError) && (
        <QueryProblem
          title="Could not verify this workspace and its members"
          onRetry={() => {
            void q.refetch();
            void workspace.refetch();
          }}
        />
      )}
      {notice && <p role="status">{notice}</p>}
      {app && <CollectionBrowser collection={collection} label="workspace members" />}
      {q.data && (
        <div className="data-surface overflow-x-auto">
          <table className="console-table w-full text-left text-xs">
            <thead>
              <tr>
                <th>Account ID</th>
                <th>Workspace role</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {collection.visible.map((m) => (
                <tr key={m.id}>
                  <td className="font-data">{m.account_id}</td>
                  <td>{m.workspace_role}</td>
                  <td>
                    <Button
                      variant="outline"
                      disabled={
                        !manage ||
                        !verified ||
                        busy ||
                        m.account_id === me?.accountId
                      }
                      onClick={() => {
                        setReview({
                          account: m.account_id,
                          role: m.workspace_role,
                          remove: true,
                        });
                        setError("");
                      }}
                    >
                      Remove
                    </Button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          {!collection.pending && collection.visible.length === 0 && (
            <p className="p-5">No workspace members returned.</p>
          )}
        </div>
      )}
      {manage && (
        <section className="collection-toolbar space-y-4">
          <h2 className="font-semibold">Add a member</h2>
          <p className="text-xs">
            Use an existing login account in this workspace's organization. The
            server rejects foreign or unknown accounts. No invitation email is
            sent.
          </p>
          <label className="block text-xs">
            Login account ID
            <input
              className="studio-select mt-2 block w-full"
              value={account}
              onChange={(e) => {
                setAccount(e.target.value);
                setReview(null);
              }}
              disabled={busy}
            />
          </label>
          <label className="block text-xs">
            Workspace role
            <select
              className="studio-select mt-2 block"
              value={role}
              disabled={busy}
              onChange={(e) => {
                setRole(e.target.value as WorkspaceRole);
                setReview(null);
              }}
            >
              <option>MEMBER</option>
              <option>WORKSPACE_ADMIN</option>
            </select>
          </label>
          <Button
            disabled={
              !verified ||
              busy ||
              !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(
                account.trim(),
              )
            }
            onClick={() => {
              setReview({ account: account.trim(), role, remove: false });
              setError("");
            }}
          >
            Review membership
          </Button>
        </section>
      )}
      {review && (
        <section className="rounded-xl border border-hairline bg-white p-5 space-y-3">
          <h2 className="font-semibold">Review access change</h2>
          <p className="break-all text-sm">
            {review.remove ? "Remove" : "Add"} {review.account}{" "}
            {review.remove ? "from" : "as " + review.role + " in"}{" "}
            {workspace.data?.name ?? app}.
          </p>
          <p className="text-xs">
            This updates workspace membership only. Other organization
            permissions and scope grants may still provide access.
          </p>
          <Button
            disabled={busy || !verified || !manage}
            onClick={() => void apply()}
          >
            {busy ? "Applying..." : "Confirm membership change"}
          </Button>
          <Button
            variant="ghost"
            disabled={busy}
            onClick={() => setReview(null)}
          >
            Cancel
          </Button>
        </section>
      )}
      {error && (
        <p role="alert" className="text-danger">
          {error}
        </p>
      )}
    </div>
  );
}
