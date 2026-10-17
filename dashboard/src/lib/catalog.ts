import { api, ApiError } from "./api";
/**
 * The model catalog: what this gateway can serve, and what one API key may actually reach.
 *
 * <p><b>Where this pattern comes from.</b> Every mature gateway ships a browsable model catalog for
 * the people who CONSUME it rather than configure it - LiteLLM calls it the AI Hub, Portkey and
 * OpenRouter both put a model directory in front of the docs. Pointsman had the data and no such
 * page: Connect > Models is the ADMIN registry editor, so a viewer or a team member could not find
 * out what exists, what it costs, or what to type.
 *
 * <p><b>It reads an endpoint the dashboard has never called.</b> {@code GET /v1/models} was already
 * built and entirely unused by this UI. It is worth reading its javadoc: the listing is computed by
 * the SAME {@code EffectiveAllowSetCalculator} the request pipeline uses, deliberately, so the
 * class of bug where a listing shows a model the request path refuses (LiteLLM #26420) cannot exist
 * here. That makes it the right source for a catalog - it can never drift from what actually works.
 *
 * <h2>The identity nuance, which the page must state rather than blur</h2>
 *
 * <p>{@code currentChain()} reads an {@code ApiKeyAuthentication}. A console session is not one, so
 * a browser call with only the session cookie falls to the anonymous all-INHERIT chain and returns
 * the SERVICEABLE CATALOG - everything the gateway could serve - not "your" models. With a real key
 * in an Authorization header the same endpoint returns exactly that key's effective allowed set.
 *
 * <p>Both readings are useful and they are different facts, so the page offers both and labels
 * which one it is showing. Calling the catalog "your models" without a key would be the same class
 * of lie as the routing page telling a reader a group would take their request.
 */

export interface CatalogEntry {
  id: string;
  /** "model" - a concrete id | "model-group" - a name the gateway routes across candidates. */
  object: string;
  created: number;
  owned_by?: string | null;
  family?: string | null;
  tier?: string | null;
  cost_per_1k?: number | null;
  modality?: string[] | null;
  context?: number | null;
  params?: string[] | null;
  tags?: string[] | null;
  /** Deprecated ids that resolve TO this model. */
  aliases?: string[] | null;
  /** True when this entry IS a deprecated alias; send `alias_for` instead. */
  deprecated?: boolean | null;
  alias_for?: string | null;
}

export interface CatalogResponse {
  object: string;
  data: CatalogEntry[];
}

export type CatalogView = "catalog" | "key";

/**
 * Fetches the catalog, optionally as a specific key sees it.
 *
 * <p>Deliberately NOT the shared {@code api()} helper: this is a data-plane path, the key rides an
 * Authorization header rather than the session cookie, and a raw key must never travel through a
 * client that might log or retry it.
 */
export async function fetchCatalog(rawKey?: string): Promise<CatalogResponse> {
  const headers: Record<string, string> = { Accept: "application/json" };
  if (rawKey) headers.Authorization = `Bearer ${rawKey}`;
  const res = await fetch("/v1/models", { headers, credentials: "same-origin" });
  if (!res.ok) {
    let message = `the catalog could not be read (${res.status})`;
    try {
      const body = await res.json();
      message = body?.error?.message ?? message;
    } catch { /* a non-JSON body is not worth surfacing raw */ }
    throw new Error(message);
  }
  return res.json();
}

export const isGroup = (e: CatalogEntry) => e.object === "model-group";
export const isAlias = (e: CatalogEntry) => e.deprecated === true;
export const isModel = (e: CatalogEntry) => !isGroup(e) && !isAlias(e);

/** What a modality token means to someone who has not read the registry docs. */
export const MODALITY_COPY: Record<string, string> = {
  TEXT: "text",
  IMAGE: "images in",
  AUDIO: "audio in",
  DOCUMENT: "documents in",
  VIDEO: "video in",
};

/** What a capability token means. These are the registry's `features`. */
export const PARAM_COPY: Record<string, string> = {
  TOOLS: "tool calling",
  JSON_MODE: "JSON mode",
  STREAMING: "streaming",
  REASONING: "reasoning",
  VISION: "vision",
};

/** A context window as a person reads it, rather than as six digits. */
export function contextCopy(context: number | null | undefined): string | null {
  if (!context) return null;
  if (context >= 1_000_000) return `${(context / 1_000_000).toFixed(context % 1_000_000 ? 1 : 0)}M tokens`;
  if (context >= 1_000) return `${Math.round(context / 1000)}K tokens`;
  return `${context} tokens`;
}

/**
 * The one thing a consumer came for: what to type.
 *
 * <p>A catalog that lists names without showing the call is a reference; with it, it is a starting
 * point. The key placeholder is deliberately obvious - a real key is never pasted into copy that
 * might be shared.
 */
export function curlFor(id: string): string {
  return [
    "curl $POINTSMAN_URL/v1/chat/completions \\",
    '  -H "Authorization: Bearer $POINTSMAN_KEY" \\',
    '  -H "Content-Type: application/json" \\',
    `  -d '{"model":"${id}","messages":[{"role":"user","content":"hello"}]}'`,
  ].join("\n");
}

/** Group entries first, then models, then deprecated aliases; alphabetical within each band. */
export function sortForDisplay(entries: CatalogEntry[]): CatalogEntry[] {
  const band = (e: CatalogEntry) => (isGroup(e) ? 0 : isAlias(e) ? 2 : 1);
  return [...entries].sort((a, b) => band(a) - band(b) || a.id.localeCompare(b.id));
}

export interface CatalogPage { items: CatalogEntry[]; total: number; page: number; size: number }
async function catalogRead<T>(path: string, rawKey?: string): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  if (rawKey) headers.Authorization = `Bearer ${rawKey}`;
  const res = await fetch(path, { headers, credentials: "same-origin" });
  if (!res.ok) throw new ApiError(res.status,`The catalog could not be read (${res.status}). Check the key and retry.`,null,null);
  return res.json();
}
export type CatalogScope = { orgId?: string; appId?: string; userId?: string; keyId?: string };
const scopeParams = (scope: CatalogScope) => Object.fromEntries(Object.entries(scope).filter(([,v]) => !!v)) as Record<string,string>;
export const catalogPage = (page: number, size: number, search: string, rawKey?: string, kind = "all", scope?: CatalogScope) => {
  const query = new URLSearchParams({ page: String(page), size: String(size), search, kind, ...(scope ? scopeParams(scope) : {}) });
  return scope ? api<CatalogPage>(`/admin/catalog/page?${query}`) : catalogRead<CatalogPage>(`/v1/catalog/page?${query}`, rawKey);
};
export const catalogEntry = (id: string, rawKey?: string, scope?: CatalogScope) => scope
  ? api<CatalogEntry>(`/admin/catalog/entry?${new URLSearchParams({ id, ...scopeParams(scope) })}`)
  : catalogRead<CatalogEntry>(`/v1/catalog/entry?${new URLSearchParams({ id })}`, rawKey);
export async function catalogLookup(ids: string[], scope: CatalogScope): Promise<CatalogEntry[]> {
  const unique = [...new Set(ids)]; const found: CatalogEntry[] = [];
  for (let offset=0;offset<unique.length;offset+=1000) found.push(...await api<CatalogEntry[]>(`/admin/catalog/lookup?${new URLSearchParams(scopeParams(scope))}`, { method:"POST",body:unique.slice(offset,offset+1000) }));
  return found;
}
