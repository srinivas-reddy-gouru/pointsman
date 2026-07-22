import { readCookie } from "@/lib/api";

/**
 * C2 — the import client. Deliberately NOT the shared api() helper: this one endpoint
 * takes a RAW text body (the operator's file, JSON or YAML, verbatim — the server is the
 * sole validator) and its 400s carry a PLAN body that must be read, not thrown away
 * (an apply-with-errors re-renders as the review step; a parse failure renders its
 * message on step 1). CSRF and the 401 rule are honored by hand here.
 */

export type PlanAction = "CREATE" | "UPDATE" | "UNCHANGED" | "ERROR";

export interface FieldChange { from: unknown; to: unknown }

export interface PlanEntry {
  kind: "provider" | "model";
  key: string;
  action: PlanAction;
  /** present only on UPDATE */
  diff: Record<string, FieldChange> | null;
  /** present only on ERROR */
  message: string | null;
  suggestion: string | null;
  /** N-2a/N-2b: successor-narrowing warnings for this entry, visible BEFORE apply — the same single
   *  derivation the read view speaks. Null/absent when nothing narrows. */
  warnings?: string[] | null;
}

export interface ImportPlan {
  entries: PlanEntry[];
  creates: number;
  updates: number;
  unchanged: number;
  errors: number;
}

export interface ImportResponse {
  dry_run: boolean;
  applied: boolean;
  plan: ImportPlan;
  /** the version the plan was computed against (dry-run) or the post-bump version (applied) */
  registry_version: number;
}

/** A 400 whose body has no plan (unparseable file) — the message renders on step 1. */
export class ImportParseError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ImportParseError";
  }
}

export async function runImport(raw: string, dryRun: boolean): Promise<ImportResponse> {
  const headers: Record<string, string> = {
    Accept: "application/json",
    "Content-Type": "text/plain",
  };
  const token = readCookie("XSRF-TOKEN");
  if (token) headers["X-XSRF-TOKEN"] = token;

  const res = await fetch(`/admin/registry/import?dry_run=${dryRun}`, {
    method: "POST",
    headers,
    credentials: "same-origin",
    body: raw,
  });
  if (res.status === 401) {
    window.location.assign("/login");
    throw new ImportParseError("Session expired.");
  }
  const payload = await res.json().catch(() => null);
  if (payload && typeof payload === "object" && "plan" in payload) {
    return payload as ImportResponse;   // 200 OR the 400-with-plan (all-or-nothing rejection)
  }
  // no plan in the body: a parse-level 400 (or an unexpected error envelope)
  const message = payload?.error?.message
    ?? "The file could not be read — expected JSON or YAML with providers/models.";
  throw new ImportParseError(message);
}
