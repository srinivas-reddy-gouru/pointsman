export interface ConfigurationGuidance {
  purpose: string; scope: string; source: string; activation: string; refusal: string; verify: string; reference: string;
}
const registry = {
  purpose: "Configure upstream access and model declarations. Enabled is saved configuration, not provider health.",
  scope: "The registry is shared across organizations; an application's allowed catalog is narrower and must be read with its virtual key.",
  source: "Registry API rows and opaque edit revisions. Per-row metadata is declared configuration; missing provenance stays unknown.",
  activation: "Authorized Save updates the row; read it back after success. Built-in provider client settings and secret values remain deployment managed. Probes are separate explicit actions that can transmit data and incur spend.",
  refusal: "Validation failure leaves a local draft. A revision conflict retains edits: inspect the current row, deliberately accept the reviewed revision, then Save again. No automatic retry or merge.",
  verify: "Check fresh row fields and revision, then use an intended application key for an explicit request. Row presence, credentials present and enabled state are separate facts.",
  reference: "how-to/add-a-provider-and-a-model.md",
};
const limits = {
  purpose: "Constrain requests, tokens, spending and concurrent work with separate units and windows.",
  scope: "Gateway-wide ceilings are shared across organizations. Organization/application/user/key constraints also apply. A deeper scope preview is not proof that a request used that path; grants govern administration separately.",
  source: "Reported settings, stored scope rules and server-provided inherited/binding references. Missing usage, reservations, reset times or applicability are unknown; different windows cannot be reduced to one numeric cap.",
  activation: "Authorized scoped saves update configuration subject to server validation and cache propagation. Gateway ceilings remain deployment managed. RPM, token and spending readouts come from loaded platform rules and require a restart to change; reported windows are those of the loaded rules. Concurrency separately reads mutable configuration at admission. A policy readout is not traffic verification.",
  refusal: "A rejected write is not saved. Keep the draft, inspect the server's binding ancestor or validation refusal, and review before submitting again.",
  verify: "Read stored and inherited values back, retain scope/window evidence and inspect a recorded refusal. A readback is not a live traffic test. Never exhaust a real budget just to complete a guide.",
  reference: "explanation/the-fixed-chain.md",
};
export const CONFIGURATION_GUIDANCE: Record<string, ConfigurationGuidance> = {
  "/connect/providers": registry,
  "/connect/models": registry,
  "/connect/keys": {
    purpose: "Authorize application calls with virtual keys; a console login and an upstream provider credential serve different purposes.",
    scope: "The selected organization/application/user and the key's actual allowed set. Parent restrictions still apply; workspace members can act only in authorized placements.",
    source: "Authorized key metadata and server inheritance/resolution fields. A blank or inherited policy is interpreted by its contract, never guessed from a friendly label.",
    activation: "Successful explicit issue/edit/rotate/revoke changes access configuration. Copy a new secret once and store it securely; guides never persist it. A click or unsaved field is a local draft.",
    refusal: "Validation or permission failures do not complete setup. Review the server refusal and preserve the intended scope before trying again.",
    verify: "Read metadata back, apply the intended key in Playground to read its caller catalog, then send deliberately and inspect exact recorded evidence.",
    reference: "how-to/issue-keys-and-set-budgets.md",
  },
  "/control/budgets": limits,
  "/admin-area/scopes": limits,
  "/control/studio": {
    purpose: "Understand reported settings and prepare only supported scalar deployment changes.",
    scope: "This gateway instance's effective-configuration projection. Use each technical key, source and unit; the API does not establish provenance beyond its reported fields.",
    source: "Current values come from the effective API. Source/default/override badges are reported metadata; drafts are separate local values.",
    activation: "Local draft; Deployment required. Review/export does not apply settings, restart or refresh. Merge only the exported keys through the documented deployment process; environment overrides may win.",
    refusal: "Invalid drafts, failed fresh reads or a changed baseline block export. Review the current value and deliberately recreate conflicting drafts; no generic settings writer exists.",
    verify: "Fetch fresh effective values after deployment, then verify the behavior you changed with appropriate evidence. A matching value is not production qualification.",
    reference: "how-to/configure-pointsman.md",
  },
  "/control/canvas": {
    purpose: "Explain request stages and supported simulations. Flowing animation is conceptual, not live tracing or a timing measurement.",
    scope: "The supplied sample and available global configuration. Unknown stages remain unknown; a simulation does not establish a caller's complete authorization or stochastic production choice.",
    source: "Reported configuration plus the explicitly requested guardrail dry run. External checks are not evaluated; missing evidence is not a pass.",
    activation: "Canvas saves no runtime settings. Trace explicitly sends the sample to the gateway dry-run API, not a model provider.",
    refusal: "A failed read or dry run leaves an unverified stage. Correct the input or retry the read deliberately; no traffic is generated by navigation.",
    verify: "Use Requests/Investigate for actual recorded outcomes. Simulated selection cannot prove availability, cost, settlement or answer quality.",
    reference: "tutorial/dashboard.md#canvas-explain-a-possible-request-path",
  },
  "/control/routing": {
    purpose: "Inspect configured groups and review local group drafts. Eligibility and the eventual selected provider/model are different facts.",
    scope: "Gateway deployment groups within each caller's allowed candidates. Weighted selection, bandit objectives and quality-guarded experimental paths have distinct contracts.",
    source: "Effective routing entries and complete ordered local drafts. Simulations explain supported rules; they are not observed traffic or proof of quality.",
    activation: "Group builder creates a Local draft; Deployment required. Whole-draft validation and export include off-page members. Export does not save a live group or restart the gateway.",
    refusal: "Keep the draft on validation failure; resolve every invalid reference before export. A limited display page is never the complete validation set.",
    verify: "Merge and deploy through the group guide, read settings back, then send deliberately with an authorized key and inspect outcomes. Final cost-arm DTO/learner semantics remain a combined-build integration dependency.",
    reference: "how-to/split-traffic-between-models.md",
  },
  "/control/delivery": {
    purpose: "Review complete forward/rollback changes and deployment instructions.",
    scope: "The imported local review package and the gateway values that can actually be compared.",
    source: "Local review artifact plus a fresh authorized configuration read; omitted fields have no inferred provenance.",
    activation: "Local draft; Deployment required. Review/export performs no deploy, restart or hot refresh. Keep secret values out of packages.",
    refusal: "Validation, stale baseline or read failure prevents a trustworthy comparison; retain the artifact and review the discrepancy before deployment.",
    verify: "Observed effective value means the fresh reported value matched. Behavior verified requires separate operation-specific evidence, not just a matching comparison.",
    reference: "how-to/configure-pointsman.md",
  },
  "/control/jev": {
    purpose: "Optionally classify a task, not judge answer quality. Jev is unnecessary for a first application request.",
    scope: "Explicitly opted-in tenants, classification destination and complete ordered canonical model-ID rankings. Cost-routing provider/model arm identities are a separate contract.",
    source: "Starter templates are unmeasured defaults. Deployed edit uses a sanitized baseline and receipt; only credential presence is shown, with secret references deployment managed.",
    activation: "Local draft; Deployment required. Consent covers conversation export to the destination. Review/export invokes no classifier; real classification can transmit data and incur spend. Bounds are not a durable dollar budget.",
    refusal: "Validation or a stale receipt retains fields. Reloading a baseline deliberately replaces local edits; review again before download. Unrelated settings and secret bindings stay omitted.",
    verify: "Validate, deploy/restart, read sanitized settings back and inspect separate authorized classification evidence. Search results, enabled state and confidence do not prove answer quality.",
    reference: "how-to/jev-routing.md",
  },
  "/control/readiness": {
    purpose: "Read actual runtime-holder values and cached observations; this is not an active probe or production-health certificate.",
    scope: "The reported instance and observation times. Never-observed, unavailable and stale are not healthy; source availability does not prove delivery or durable storage.",
    source: "Fixed allowlisted holders and cached evidence, with only reported provenance. No environment dump or remote learner-settings query.",
    activation: "Read-only Observed effective value. Operational settings remain deployment managed; reading does not refresh, probe or recover anything.",
    refusal: "Unauthorized or failed reads leave observations unknown. Retry the read explicitly or follow the operator runbook.",
    verify: "Follow the cited runbooks for operation-specific evidence. A value, timestamp or available bean alone is not Behavior verified.",
    reference: "reference/dashboard-configuration.md",
  },
  "/observe/requests": {
    purpose: "Inspect exact recorded outcomes, separate from current configuration and live health.",
    scope: "Only records authorized for this account. A ledger ID is numeric; X-Request-ID log correlation and the gateway UUID are different identifiers.",
    source: "Usage-ledger records and their recorded timestamps. Missing tokens/cost/status are unknown; a recent response may not yet have a record.",
    activation: "Reading is an observation, not a configuration write, provider probe or accounting repair.",
    refusal: "Not found may mean unavailable, not yet recorded or outside this account's access. Retry an exact ID deliberately; never substitute the latest row.",
    verify: "Compare the gateway UUID when present and inspect status, attribution and refusal evidence. Recorded 2xx alone does not establish stream completion, final billing settlement or quality.",
    reference: "how-to/diagnose-a-request.md",
  },
};
CONFIGURATION_GUIDANCE["/observe/investigate"] = CONFIGURATION_GUIDANCE["/observe/requests"];

CONFIGURATION_GUIDANCE["/admin-area"] = limits;
CONFIGURATION_GUIDANCE["/connect/playground"] = {
  purpose: "Send an application request deliberately using its virtual key. It may transmit data and incur spend; loading a page or reading the caller catalog sends no completion.",
  scope: "Only the catalog read with the applied application key establishes its available choices. Console login and unrestricted registry inventory do not grant model access.",
  source: "Response headers/body are observations of this send, not saved settings or a complete trace. Missing headers and usage stay unknown.",
  activation: "Only explicit Send calls the provider path. Applying a key only reads its catalog; provider probes are separate potentially billable actions.",
  refusal: "A refused or failed request is not successful setup. Preserve safe correlation for inspection; never copy credentials, prompt or output into a URL or guide preference.",
  verify: "Copy correlation, browse Requests and enter the exact numeric ledger ID. X-Request-ID is not a ledger ID; compare the gateway UUID where available. Recording may lag, and 2xx alone does not prove stream completion, settlement or quality.",
  reference: "tutorial/dashboard.md#2-give-an-application-access-and-verify-a-request",
};
