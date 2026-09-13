import { QueryLoading, QueryProblem } from "@/components/observe/QueryStatus";
import { Navigate } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import { useAuth } from "@/auth/AuthContext";
import { hierarchy } from "@/lib/hierarchy";

/**
 * Slice 1a — the role-scoped ROOT resolver ({@code /admin-area}). Each role enters the drill at the
 * level it owns and can never navigate above it (the cosmetic half of M-CROSS-ORG-ISOLATION; the
 * endpoint gate is the real half):
 *   ADMIN → the org roster · TENANT_ADMIN/VIEWER → their org's Apps · WORKSPACE_ADMIN → their app's Keys.
 */
export default function AdminHierarchyHome() {
  const { me } = useAuth();
  if (!me) return null;

  if (me.role === "ADMIN") {
    return <Navigate to="/admin-area/orgs" replace />;
  }
  if ((me.role === "TENANT_ADMIN" || me.role === "VIEWER") && me.orgId) {
    return <Navigate to={`/admin-area/orgs/${me.orgId}/apps`} replace />;
  }
  // WORKSPACE_ADMIN / MEMBER: their root is one app's keys — resolve its org for the full route.
  const appId = me.workspaces[0]?.workspaceId;
  return appId ? <WorkspaceRootRedirect appId={appId} /> : <Navigate to="/observe/analytics" replace />;
}

function WorkspaceRootRedirect({ appId }: { appId: string }) {
  const q = useQuery({ queryKey: ["hier-app", appId], queryFn: () => hierarchy.app(appId) });
  if (q.isError) return <QueryProblem title="Could not load your workspace" onRetry={() => void q.refetch()} />;
  if (q.isLoading) return <QueryLoading label="Loading your workspace..." />;
  if (!q.data) return <Navigate to="/observe/analytics" replace />;
  return <Navigate to={`/admin-area/orgs/${q.data.org_id}/apps/${appId}/keys`} replace />;
}
