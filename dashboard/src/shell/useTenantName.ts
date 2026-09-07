import { useQuery } from "@tanstack/react-query";
import { hierarchy } from "@/lib/hierarchy";
import { useAuth } from "@/auth/AuthContext";

/**
 * Whose console is this - the platform's, or one customer's.
 *
 * <p>A console that always says "Pointsman" tells a customer's admin nothing about which tenant
 * they are looking at, and tells them the operator's brand rather than their own. Portkey resolves
 * this the same way: the wordmark slot carries the ORGANIZATION for a member of one, and the
 * product name for whoever runs the platform.
 *
 * <p>The second benefit is the one that matters operationally. An operator narrowing to a tenant
 * and an admin who only ever has one look at otherwise identical screens, so the wordmark is the
 * cheapest possible answer to "whose numbers am I about to act on?".
 *
 * <h2>The branch, and why it is on ROLE rather than on the org id alone</h2>
 *
 * <p>An ADMIN is cross-tenant by definition - Observe and Admin both span organizations for them,
 * so no single org name would be true. An ADMIN may still carry an {@code orgId}: {@code
 * CoreProjector.projectAccount} derives NOTHING for that combination, which is a known trap
 * recorded in docs/ui-onboarding.md, and reading the name off it would put a tenant's brand on a
 * cross-tenant console. So role decides, and the id is only consulted below ADMIN.
 *
 * <p>{@code GET /admin/organizations/{id}} needs VIEWER on that org, which every org-scoped account
 * holds for its own, so this never 403s for the person it is for.
 */
export function useTenantName(): { name: string | null; pending: boolean } {
  const { me } = useAuth();
  // An operator's console is the platform's. Decided before any fetch, so it never flashes a name.
  const tenantId = me && me.role !== "ADMIN" ? me.orgId : null;

  const q = useQuery({
    queryKey: ["org-name", tenantId],
    queryFn: () => hierarchy.org(tenantId!),
    enabled: tenantId != null,
    staleTime: 5 * 60_000,   // a tenant's own name does not move; do not refetch it on every mount
    retry: false,
  });

  if (tenantId == null) return { name: null, pending: false };
  /*
   * A failed read falls back to the product name rather than blanking the slot. It is never wrong -
   * this IS Pointsman - and an empty corner reads as a broken page, which is a worse thing to show
   * than a less specific truth.
   */
  return { name: q.data?.name ?? null, pending: q.isPending };
}
