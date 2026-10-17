import { api } from "@/lib/api";
import type { EffectiveLimits, RollupView } from "@/lib/hierarchy";

/**
 * Typed client for virtual keys (/admin/organizations/{orgId}/keys, /admin/keys/{id}/*),
 * all through api<T>() — snake_case, uniform with the rest of /admin/**.
 *
 * The once-only contract (verified against IssuedKeyResponse/KeyResponse):
 *  · create/rotate return IssuedKey — the raw `key` is present EXACTLY ONCE, the only
 *    place the gateway ever emits it (it stores only the hash);
 *  · list returns Key[] — key_prefix only, NEVER the raw key.
 * The UI holds a raw key only in React state, never persists it, and sends it to no
 * endpoint except the real /v1 test call (that one is a raw fetch, not this client).
 */

/** The full raw key — returned ONCE by create/rotate, never recoverable. */
export interface IssuedKey {
  id: string;
  key: string;                    // raw, once
  key_prefix: string;
  label: string | null;
  allowed_models: string[] | null;
  budget_usd: number | null;
  rate_limit_rpm: number | null;
  rate_limit_tpm: number | null;
  expires_at: string | null;
}

/** The listable shape — prefix only, no raw key ever. */
export interface Key {
  /** V34 surface: whose the credential is. UNCLASSIFIED = issued before the distinction
   *  existed and nobody was asked - enforces as service, must SURFACE as itself. */
  kind: "PERSONAL" | "SERVICE" | "UNCLASSIFIED";
  owner_account_id?: string | null;
  owner_username?: string | null;
  /** V37 semantics: COARSE (first request of a window, per instance). Null = NEVER used -
   *  a different story from long-unused (mistaken provisioning vs forgotten integration). */
  last_used_at?: string | null;
  id: string;
  key_prefix: string;
  label: string | null;
  /** ACTIVE | SUSPENDED | REVOKED | EXPIRED (from KeyResponse) — shown in the key detail panel. */
  status: string;
  allowed_models: string[] | null;
  budget_usd: number | null;
  rate_limit_rpm: number | null;
  rate_limit_tpm: number | null;
  expires_at: string | null;
  created_at: string;
  // Slice 2b — server-resolved set/effective per metric (keys-leaf listings only). The column reads this.
  effective_limits?: EffectiveLimits | null;
  // Slice 3c — the rollup spend triple (null = no rollup row this window). The bar + KeyDetail read this.
  rollup?: RollupView | null;
}

export interface IssueKeyRequest {
  /** V34: REQUIRED, no default - the server refuses an absent kind. The owner of a personal
   *  key is the SESSION's account, captured server-side; the body never carries an owner. */
  kind: "personal" | "service";
  label?: string | null;
  allowed_models?: string[];      // empty/absent = all models
  budget_usd?: number | null;
  rate_limit_rpm?: number | null;
  rate_limit_tpm?: number | null;
  expires_at?: string | null;     // null = non-expiring
}

export interface KeyPolicyRequest {
  default_model?: string | null;
  unknown_model?: string | null;
  on_denied?: string | null;
  successor_inherits_allowlist?: boolean | null;
  fallback_mode?: string | null;
  route_preference?: string | null;
  /** V65: overrides pointsman.resolution.omitted-model for this key; null = the global setting. */
  omitted_model?: "route" | "refuse" | null;
}

/**
 * One field of a key's model resolution (16 Oct 2026): what the key stores, what its requests get, and where that
 * comes from. The server computes `effective` with the request path's own precedence; this client never recomputes it.
 */
export interface ResolutionField {
  stored: string | null;
  effective: string | null;
  source: "key" | "tenant" | "gateway" | "none";
  /** what requests would get with nothing stored on the key: the tenant default, or the gateway setting */
  inherited: string | null;
}

/** GET /admin/keys/{id}/resolution. Carries every field the full-replace policy PUT needs, so an edit drops nothing. */
export interface KeyResolution {
  key_id: string;
  default_model: ResolutionField;
  omitted_model: ResolutionField;
  unknown_model: ResolutionField;
  on_denied: ResolutionField;
  fallback_mode: string | null;
  route_preference: string | null;
  successor_inherits_allowlist: boolean | null;
  tenant_default_model: string | null;
}

export const keys = {
  labels: (orgId: string, ids: string[]) => api<{ id: string; label: string | null; key_prefix: string }[]>(`/admin/organizations/${encodeURIComponent(orgId)}/keys/labels`, { method: "POST", body: ids }),
  resolution: (keyId: string) => api<KeyResolution>(`/admin/keys/${keyId}/resolution`),
  // Slice 1a made this endpoint paginated ({items,…}); unwrap the first page to keep the Key[]
  // contract for the existing Connect-keys / Analytics consumers (size=100 bound, same as orgs.list).
  list: (orgId: string) =>
    api<{ items: Key[] }>(`/admin/organizations/${orgId}/keys?size=100`).then((p) => p.items),
  page: (orgId: string, page: number, size: number, search: string, unclassified = false) =>
    api<{ items: Key[]; total: number; page: number; size: number; unclassified_total: number }>(
      `/admin/organizations/${encodeURIComponent(orgId)}/keys/browse?${new URLSearchParams({
        page: String(page), size: String(size), search, unclassified: String(unclassified),
      })}`),
  create: (orgId: string, body: IssueKeyRequest) =>
    api<IssuedKey>(`/admin/organizations/${orgId}/keys`, { method: "POST", body }),
  /** Slice 1a — issue a STANDALONE key under an app (no user attribution; server sets app + org). */
  createInApp: (appId: string, body: IssueKeyRequest) =>
    api<IssuedKey>(`/admin/apps/${appId}/keys`, { method: "POST", body }),
  /** Slice 1b — issue a key ATTRIBUTED to a user; the server derives app + org from the user. */
  createForUser: (userId: string, body: IssueKeyRequest) =>
    api<IssuedKey>(`/admin/users/${userId}/keys`, { method: "POST", body }),
  /** V34: settle an UNCLASSIFIED key's kind, once. Declared kinds 409 with a reissue steer. */
  classify: (keyId: string, body: { kind: "personal" | "service"; owner_account_id?: string }) =>
    api<Key>(`/admin/keys/${keyId}/kind`, { method: "PUT", body }),
  /** New raw key returned ONCE; old key rides a grace window server-side. */
  rotate: (keyId: string) =>
    api<IssuedKey>(`/admin/keys/${keyId}/rotate`, { method: "POST" }),
  revoke: (keyId: string) =>
    api<void>(`/admin/keys/${keyId}`, { method: "DELETE" }),
  updatePolicy: (keyId: string, body: KeyPolicyRequest) =>
    api<Key>(`/admin/keys/${keyId}/policy`, { method: "PUT", body }),
  // (The key limit write goes through hierarchy.updateLimits("key", …) — one client for the one
  // endpoint. A duplicate updateLimits here had zero callers and was removed in the honesty cleanup.)
};
