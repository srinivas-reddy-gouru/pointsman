import { api } from "@/lib/api";

/**
 * Typed client for the registry control plane (/admin/registry/**) — mirrors
 * the auth object pattern: every call goes through api<T>() (CSRF echo, 401
 * redirect, ApiError envelope — never a raw fetch).
 *
 * Wire casing: snake_case throughout, uniform with the rest of /admin/**
 * (the model DTOs were flipped in the casing-unification commit; pinned
 * server-side by RegistryModelWireFormatTest). /admin/auth/* remains the one
 * camelCase exception — see the note in lib/api.ts.
 *
 * ADMIN-gated server-side (class-level @PreAuthorize) — the UI hides these
 * pages from non-admins (cosmetic, D1); the server is the gate.
 */

/* ── Providers ─────────────────────────────────────────────────────────────── */

export type AdapterType = "openai_compatible" | "openai" | "anthropic" | "ollama";

/**
 * The CLOSED quirk vocabulary (registry/QuirkSet.java — unknown keys/values
 * REFUSE server-side at write time). Wire values are the lowercase enum names.
 */
export interface Quirks {
  maxTokensField?: "max_tokens" | "max_completion_tokens";
  streamUsage?: "none" | "stream_options";
  reasoningField?: "none" | "reasoning_content";
  systemRole?: "system" | "developer" | "prepend_user";
  temperatureClamp?: [number, number];
  errorGrammar?: "openai" | "google";
  reasoningTokens?: "included_in_completion" | "excluded_from_completion";
}

export interface Provider {
  revision?: string;
  id: string;
  name: string;
  adapter_type: AdapterType;
  base_url: string | null;
  credential_ref: string | null;
  /** Computed server-side: does the env var behind credential_ref exist? */
  credential_resolves: boolean;
  quirks: Quirks | null;
  extra_headers: Record<string, unknown> | null;
  timeout_ms: number | null;
  enabled: boolean;
  /** "ok" | "failed: <reason>" | null (never probed) */
  probe_status: string | null;
  probe_at: string | null;
}

export interface ProviderRequest {
  name: string;
  adapter_type: AdapterType;
  base_url?: string | null;
  credential_ref?: string | null;
  quirks?: Quirks;
  extra_headers?: Record<string, unknown>;
  timeout_ms?: number | null;
  enabled: boolean;
}

/* ── Models ────────────────────────────────────────────────────────────────── */

export type Lifecycle = "ACTIVE" | "DEPRECATED" | "RETIRED";

export interface Model {
  revision?: string;
  id: string;
  provider_name: string;
  model_id: string;
  aliases: string[] | null;
  input_per1k: number | null;
  output_per1k: number | null;
  /** Declared prompt-cache rates per 1k tokens. null = UNDECLARED, and the gateway then prices
   *  cached tokens at the full input rate - arithmetic that errs by OVERSTATING, so a budget
   *  refuses early rather than late. Wire spelling is the digit trap the server documents:
   *  cache_read_per1k here, cache_read_per_1k as the DB column. */
  cache_read_per1k: number | null;
  cache_write_per1k: number | null;
  context_window: number | null;
  max_output: number | null;
  max_input?: number | null;
  context_overflow?: "REFUSE" | "TRUNCATE" | null;
  capabilities: Record<string, unknown> | null;
  fallback_model: string | null;
  enabled: boolean;
  deprecated_at: string | null;
  tags: string[] | null;
  lifecycle: Lifecycle | null;
  retirement_date: string | null;
  successor_model: string | null;
  family: string | null;
  created_at: string;
  updated_at: string;
  /** N-2a/N-2b: the DERIVED successor-narrowing warnings — what this RETIRED model claimed that its
   *  successor lacks. Absent/omitted when nothing narrowed (silence is the signal — no cry-wolf);
   *  identical regardless of which door created the edge (API / import / seed). */
  warnings?: string[] | null;
}

export interface ModelRequest {
  provider_name: string;
  model_id: string;
  aliases?: string[];
  input_per1k?: number | null;
  output_per1k?: number | null;
  cache_read_per1k?: number | null;
  cache_write_per1k?: number | null;
  context_window?: number | null;
  max_output?: number | null;
  max_input?: number | null;
  context_overflow?: "REFUSE" | "TRUNCATE" | null;
  capabilities?: Record<string, unknown> | null;
  fallback_model?: string | null;
  enabled: boolean;
  deprecated_at?: string | null;
  tags?: string[];
  /** Absent reads as ACTIVE server-side; non-ACTIVE updates MUST send it (REQ-REG-03). */
  lifecycle?: Lifecycle;
  /** Required when lifecycle=DEPRECATED (REQ-REG-04). */
  retirement_date?: string | null;
  /** RETIRED needs a valid non-RETIRED successor OR no_successor_ack. */
  successor_model?: string | null;
  family?: string | null;
  no_successor_ack?: boolean;
}

/* ── The client ────────────────────────────────────────────────────────────── */

const PROVIDERS = "/admin/registry/providers";
const MODELS = "/admin/registry/models";

export interface RegistryPage<T> { items: T[]; total: number; page: number; size: number; modelCounts: Record<string, number> }

export const providers = {
  entry: (name: string) => api<Provider>(`${PROVIDERS}/entry?${new URLSearchParams({name})}`),
  page: (page = 0, size = 25, search = "") => api<RegistryPage<Provider>>(`${PROVIDERS}/page?${new URLSearchParams({ page: String(page), size: String(size), search })}`),
  list: () => api<Provider[]>(PROVIDERS),
  create: (body: ProviderRequest) => api<Provider>(PROVIDERS, { method: "POST", body }),
  update: (id: string, body: ProviderRequest) =>
    api<Provider>(`${PROVIDERS}/${id}`, { method: "PUT", body }),
  edit: (id: string, revision: string | undefined, body: Partial<ProviderRequest>) => {
    if (!revision) return Promise.reject(new Error("Reload this row to obtain its edit revision."));
    return api<Provider>(`${PROVIDERS}/${id}`, { method: "PATCH", body: { ...body, expected_revision: revision } });
  },
  remove: (id: string) => api<void>(`${PROVIDERS}/${id}`, { method: "DELETE" }),
  /** 1-token health probe; returns the updated row (probe_status/probe_at). */
  probe: (id: string, model?: string) =>
    api<Provider>(`${PROVIDERS}/${id}/probe${model ? `?model=${encodeURIComponent(model)}` : ""}`,
      { method: "POST" }),
};

export const models = {
  entry: (id: string) => api<Model>(`${MODELS}/${id}`),
  availableIds: async (ids: string[]) => {
    const unique = [...new Set(ids)];
    if (unique.length === 0) return api<string[]>(`${MODELS}/availability`, { method: "POST", body: [] });
    const found: string[] = [];
    // Bound each request and allow only one lookup in flight, even for a large draft.
    for (let offset = 0; offset < unique.length; offset += 1000) {
      found.push(...await api<string[]>(`${MODELS}/availability`, { method: "POST", body: unique.slice(offset, offset + 1000) }));
    }
    return found;
  },
  page: (page = 0, size = 25, search = "", enabledOnly = false) => api<RegistryPage<Model>>(`${MODELS}/page?${new URLSearchParams({ page: String(page), size: String(size), search, enabledOnly: String(enabledOnly) })}`),
  list: () => api<Model[]>(MODELS),
  create: (body: ModelRequest) => api<Model>(MODELS, { method: "POST", body }),
  update: (id: string, body: ModelRequest) =>
    api<Model>(`${MODELS}/${id}`, { method: "PUT", body }),
  edit: (id: string, revision: string | undefined, body: Partial<ModelRequest>) => {
    if (!revision) return Promise.reject(new Error("Reload this row to obtain its edit revision."));
    return api<Model>(`${MODELS}/${id}`, { method: "PATCH", body: { ...body, expected_revision: revision } });
  },
  remove: (id: string) => api<void>(`${MODELS}/${id}`, { method: "DELETE" }),
};

/** Authorized registration identities; missing/disabled references stay distinct from unloaded pages. */
export type GroupReference = Pick<Model, "id" | "provider_name" | "model_id" | "enabled">;
export const groupDrafts = {
  references: (ids: string[]) => api<GroupReference[]>("/admin/registry/group-drafts/references", { method: "POST", body: ids }),
  validate: (draft: import("./groupDraft").GroupDraft) => api<{ errors: string[]; models: GroupReference[] }>("/admin/registry/group-drafts/validate", {
    method: "POST", body: { ...draft, objective: draft.strategy === "bandit" ? draft.objective : undefined },
  }),
};

export interface RegistrySummary { providers: number; enabledProviders: number; models: number; enabledModels: number; runtimeModels: number; runtimeTools: number; missingCredentials: number; registryVersion: number }
export const registrySummary = () => api<RegistrySummary>("/admin/registry/summary");

/** Send only deliberate form changes; a conflict still requires current-row review and manual Save. */
export function changedRegistryFields<T extends object>(before:T,proposed:T):Partial<T>{return Object.fromEntries(Object.entries(proposed).filter(([key,value])=>JSON.stringify(value)!==JSON.stringify(before[key as keyof T]))) as Partial<T>;}
