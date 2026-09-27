# Configuration studio and dashboard experience

This change makes configuration easier to understand and explore while preserving the
existing gateway and policy APIs. It is isolated on `feat/configuration-studio`, based on
qualification commit `99ec5482`. It does not change or restart the qualification deployment.

## Product direction

Combine a calm operator console with interactive explanations where an action has a useful
observable consequence. Dense tables remain quiet and readable. Configuration has an
outcome-first entry point: routing, guardrails, budgets and cache. Motion marks selection
and state changes; it does not decorate telemetry or imply activity.

The intended journey is:

1. **Explore:** read the effective value, provenance, purpose and application mode.
2. **Try:** use a local draft, routing rehearsal, budget example or explicit cache probe.
3. **Review:** compare baseline and proposed values; resolve invalid or stale drafts.
4. **Export or save:** use a reviewed partial YAML file for deployment settings, or the
   existing authorized editor for supported live policy changes.
5. **Verify:** fetch effective settings again and inspect actual behavior after application.

## What is implemented

### Shared console, every registered page

- Consistent navigation, headings, working surfaces, table treatment and loading states.
- Cmd/Ctrl+K search by page name, purpose or task. Results use existing role visibility.
- A page guide with purpose, three next actions, limitations and relevant links.
- Existing mobile navigation, keyboard focus, dialogs and reduced-motion behavior retained.
- Global mock banner remains explicit; production bundles exclude the mock middleware.

These are shared improvements across the console. The detailed interactive redesign centers
on configuration and Canvas; this change does not replace every existing specialized editor
or analytics visualization.

### Configuration studio: `/control/studio`

Administrator-facing view of the existing `/admin/control/effective` response. Every reported
setting can be searched across the four areas and filtered by application mode. Details show
its technical key, description, fetched value and source, including environment overrides.

A reviewed allowlist supports boolean and numeric drafts for cache enablement, minimum prompt
length, exact-cache entry ceiling/lifetime, semantic lifetime/threshold, refresh-on-hit,
fallback attempt cap/tier-up, smart routing and the guardrail chain. Other values remain
inspect-only with links to dedicated tools. Derived counts and structured projections are
never treated as writable configuration just because their JSON shape is simple.

Drafts are held only in the Studio page's memory. Switching areas and refreshing values keeps
them; leaving the page clears them. The page tells the operator to export before leaving and
registers a browser unload warning while drafts exist. No browser storage contains drafts,
credentials or prompts. Persistent multi-page drafts are not implemented.

Review includes baseline/proposal, application mode and environment precedence warnings.
Export is blocked for empty, invalid, missing or changed-baseline settings, and after a failed
configuration refresh. Failed refresh retains the user's draft. Export creates a **partial**
YAML property map, with explicit NOT APPLIED and deployment-validation comments; it does not
replace an entire application configuration or call a mutation endpoint.

Client validation covers reviewed type/range limits, including Java integer bounds. Server
startup validation, cross-property rules and operator deployment checks remain authoritative.
The UI cannot prevent a remote configuration change after its latest fetch. There is no
atomic compare-and-apply or server-side draft validation API in this change.

### Cache experiment

Two labeled prompts are sent only on **Measure this pair**, through the existing API client
and `/admin/cache/probe` implementation. The UI warns that a configured hosted embedder may
receive the text. The probe does not write cache entries. It is not auto-run on page load or
window focus.

A keyboard-operable native slider compares the measured similarity to a local trial threshold.
This is a score comparison, not a promised cache hit: verifier results and the complete cache
contract still matter. Edited prompts make the previous measurement explicitly stale. Probe
failures and unmeasured similarity remain visible. Adding a threshold creates a draft only.
In mock preview the score is fixture output, identified by the global sample-data banner.

### Budget planning sandbox

Example cap, spend and daily-rate fields update remaining funds, the used percentage and a
simple days estimate. The page explicitly identifies these as example inputs. It excludes
pending reservations, price changes and budget resets. Blank, negative and nonfinite values
are invalid. A link takes the operator to the existing real budget editor.

### Canvas and configuration pages

Canvas uses nine ordered, responsive cards rather than a cramped horizontal strip. Example
requests help start a trace. All editable probe fields have accessible labels. Results retain
the traced input snapshot, including the tools requirement, and changed inputs prompt a new
trace. Configuration-read errors are visible and prevent starting a new trace.

Routing, Cache and Budgets link directly to the relevant studio area. Existing read-only
configuration rows gain readable titles while retaining technical keys and mutability badges.
Existing live guardrail and budget editors retain their server semantics.

## Page coverage and intent

| Page | Main operator question addressed by its guide |
| --- | --- |
| Providers | What can this gateway call, and what does enabled prove? |
| Models | Are capabilities, prices and token metadata correct? |
| Model catalog | What can my caller request? |
| Playground | What happened on an actual provider request? |
| API keys | Does this application have the intended scope and limits? |
| Import | What registry changes will this import make? |
| Configuration studio | What is running, and what would I change? |
| Canvas | Where does a request go through the gateway? |
| Routing | How are selection and fallback determined? |
| Guardrails | Which rule runs at which stage and scope? |
| Budgets & limits | Which ceiling actually applies? |
| Cache | Why might an answer be reused? |
| Data retention | What data remains, and for how long? |
| Overview | Is the operating picture fresh and complete? |
| Analytics | What explains workload and cost distribution? |
| Budget usage | Which ownership scope is near its ceiling? |
| Requests | What evidence explains an individual request? |
| Learning | How do selected and served models differ? |
| Belief state | What evidence supports a learner estimate? |
| Convergence | How is routing changing over comparable windows? |
| Guardrail health | Are guardrails degraded or failing? |
| Organizations and hierarchy drill | How are access and limits inherited? |
| Scope tree | How far will a parent policy change reach? |
| Onboard people | What access does this teammate need? |
| Organization setup | What order brings an organization online safely? |

Guidance links are role-filtered. Server authorization remains the boundary; sidebar hiding
is not a permission mechanism.

## Research and design decisions

- [Carbon form guidance](https://carbondesignsystem.com/components/form/usage/) informs
  visible labels, helper text and actionable validation beside the field.
- [Carbon slider guidance](https://carbondesignsystem.com/components/slider/usage/) informs
  the use of a slider for exploring a numeric range; the exact numeric setting remains
  editable and reviewable separately.
- [W3C slider pattern](https://www.w3.org/WAI/ARIA/apg/patterns/slider/) and
  [ARIA practices](https://www.w3.org/WAI/ARIA/apg/practices/) support native semantics,
  named controls and keyboard operation. We use an HTML range input instead of implementing
  a custom drag-only interaction.
- [Cloudflare's AI dashboard onboarding update](https://developers.cloudflare.com/changelog/post/2026-02-19-ai-dashboard-experience-improvements/)
  is a reference for making the next useful action apparent. The Pointsman application here
  is task search, page guidance and direct paths from explanation to tools.
- [Portkey's load-balancing documentation](https://docs1.portkey.ai/docs/product/ai-gateway/load-balancing)
  is a routing-product reference. Pointsman's rehearsal continues to expose its own actual
  routing model; no competitor behavior is presented as implemented functionality.

These are design references, not evidence that the UI outperforms another gateway. A useful
subsequent usability study would give new operators three tasks: explain a fallback, prepare
a cache-threshold change, and find the effective budget for a key. Observe completion time,
wrong turns and whether they can correctly state when a change becomes active.

## Validation and release boundary

Run from `dashboard/`:

```bash
npm run type-check
npm run lint
npm test -- --maxWorkers=2
npm run build
npm run dev:mock -- --host 127.0.0.1 --port 5182 --strictPort
```

Automated checks cover draft types/ranges, typed YAML, refused projections, baseline conflicts,
failed refresh retention and export blocking, explicit reset, cross-area search, page-guide
coverage, role-filtered keyboard search, and trace snapshot consistency. Existing editor,
authorization presentation, API, cache-probe and rendering tests remain in the full suite.

Browser review covers desktop/narrow layout, native keyboard slider operation, demo cache
measurement and review-dialog content. This local preview uses synthetic fixtures; it does
not qualify live gateway permissions, persistence, providers or performance.

Before merging into a release, review this branch against the then-current main, serve its
production assets on a disposable gateway, and smoke-test administrator and non-administrator
sessions with real read APIs and one explicit cache probe. Confirm environment-overridden
configuration remains correctly labeled. Do not rebuild or restart the running qualification
candidate to preview this UI. No remote load or soak run is part of this dashboard change.


### Local verification record

- Full dashboard suite: **693 passed across 63 files**, including 20 new tests.
- TypeScript, ESLint and production build: passed.
- Mock browser smoke: all 24 administrator navigation destinations rendered their expected
  main heading at 390 CSS pixels without document-level horizontal overflow. Tenant-only
  retention is covered by the automated suite, not that administrator browser traversal.
- Desktop studio and phone cache/Canvas layouts visually inspected; cache measurement,
  keyboard threshold adjustment, draft review and the zero-daily-spend example exercised.
- After final copy/link refinements, focused studio/Canvas/charset checks rerun.
- Build warnings remain: the existing eagerly bundled app exceeds Vite's 500 kB chunk
  advisory, and the existing Vite config needs migration for a future native config loader.
  They do not fail the current build. This work adds no dependency or lockfile change.

No gateway estate, load test, provider call or remote deployment was started for this work.
The running qualification candidate and its results are outside this verification record.

## Follow-up: human names before deployment keys

The normal settings list now leads with intentional labels such as **Provider recovery delay**,
**Default model selection**, and **Organization-wide spending ceiling**. Application badges
say **Restart required**, **Operator refresh**, or **Runtime setting**. Technical keys and exact
JSON values live in collapsed **Technical details**, and exact-key search still finds settings.
Exports continue to use the original keys and raw units.

Read displays format known durations, byte ceilings and monetary micro-units. Examples:
`60000` milliseconds becomes `1 minute`, `67108864` bytes becomes `64 MiB`, and `1200000`
micro-dollars becomes `$1.2 USD`. Similarity stays a cosine score; it is never labeled as a
percentage probability. Only declared nullable ceiling fields say Uncapped. Unknown absence
says Not set. Display metadata is separate from the write/export allowlist.

The production UI references show complementary patterns:

| Reference | Documented pattern | Pointsman application |
| --- | --- | --- |
| [Cloudflare caching](https://developers.cloudflare.com/ai-gateway/features/caching/) | Dashboard Settings exposes Cache Responses; API and per-request headers remain documented separately. | Lead with an understandable operation; retain exact deployment vocabulary in technical details. |
| [LiteLLM model comparison](https://docs.litellm.ai/docs/proxy/model_compare_ui) | Model selectors and basic parameters; additional model-specific options under advanced parameters. | Keep frequent decisions visible and make technical depth optional. |
| [Portkey conditional routing](https://docs1.portkey.ai/docs/product/ai-gateway/conditional-routing) | Config creation and IDs, JSON examples and a tree representation. | Keep an inspectable configuration representation alongside the guided interaction. |

These conclusions are based on official documentation, not a claim that every competitor
screen was inspected in a signed-in account. Pointsman's next product distinction should be
explaining the **effect, scope, activation method and verification** of a setting together.
Hiding its key alone is not enough; neither is adding an Apply button without a supported API.

### Live preview connection decision

A read-only inventory found no local gateway containers/listeners. The only remote gateway
container was `v1qual-g7r-12h-gateway-1`, in the active qualification stack. No gateway HTTP
request, dashboard login, probe or polling connection was made. The preview remains explicitly
mocked. A live dashboard would introduce management reads and could allow mutation/probe
traffic that the qualification workload did not schedule.

Use a separately isolated development instance for live UI work, or wait until the entire
qualification chain releases the candidate, including any automatic follow-up run. At that
point, recheck the actual endpoint, use authenticated access through the local proxy/tunnel,
and disable mock mode. Do not reuse qualification stores for an exploratory UI instance, expose
management ports publicly, bypass authentication, or label fixture data as live telemetry.

Follow-up validation: **706 tests passed in 64 files**, TypeScript and ESLint passed, production
build passed with the same existing warnings. New coverage verifies intentional names for all
statically projected backend keys, display conversions, nullable limits, retained identifiers,
collapsed technical details, and separation of labels from write permissions. Browser checks
confirmed exact-key search and disclosure of the original value beside the readable display.

## Follow-up: modern workspace presentation

The visual redesign now spans Connect, Control, Observe and Admin, including the
organization/app/user/key hierarchy and tenant-specific settings. A dark desktop navigation
rail separates destinations from the light workspace; each principal page has a purpose
label, icon and consistent heading. Studio and Login retain their custom introductions.

The deeper layout changes are:

- **Providers:** card library with a table alternative, inventory summaries, credential and
  probe state, and existing Test/Configure/Delete actions. A failed model inventory displays
  Unavailable; an enabled provider is explicitly not a health assertion.
- **Models:** registry and provider-coverage summaries above the grouped model tables.
- **Observation:** stronger metric hierarchy, chart panels, refresh controls and shared data
  tables. Existing pause, refresh and unavailable-data behavior remains intact.
- **Configuration:** clearer panel grouping, tab treatment and workspace identity around
  the existing plain-language settings, technical disclosures and interactive studio.
- **Administration:** consistent headings, collection toolbars and locally scrolling tables.
- **Import:** wrapping header actions and a stacked progress rail on phones. The old negative
  outer margin overflowed the workspace at narrow widths and has been removed.

No backend, gateway configuration, new API polling, dependency or lockfile change is included.
No live qualification gateway was contacted. Preview remains sample data.

### Validation

- Full dashboard suite: **709 passing tests across 64 files**. Three added provider tests
  cover switching layouts without writes, opening the existing editor, and unavailable model
  counts when the supporting inventory read fails.
- After the final Import layout adjustment and provider markup cleanup, **24 focused tests**
  passed across Providers and Import. TypeScript, ESLint and the production build passed.
- All 24 administrator navigation destinations were traversed in the mock browser at
  **325 CSS pixels**; expected headings were checked and workspace overflow was inspected.
  Import was repaired and rechecked at that width. Dense tables retain their own scroll area.
- Desktop Provider, Overview and Cache layouts were visually inspected. Mobile navigation
  search, card/table switching and the existing provider editor were exercised. No provider
  test or configuration mutation was sent to a real gateway.
- Existing Vite chunk-size and future config-loader warnings remain. This is UI validation,
  not an additional gateway qualification gate or a full accessibility audit.

The separate development-instance/release smoke described above remains necessary before
shipping these assets. Do not replace or restart the candidate in an active soak to preview it.

## Follow-up: explain, explore and trace

Three workspaces now have explicit, different purposes:

| Workspace | User question | Interaction | Boundary |
| --- | --- | --- | --- |
| Configuration Studio | What does this setting do, and what would I change? | Read the baseline, explore selected local drafts, review/export a difference. | No deployment or live configuration write. |
| Request Canvas | Where in the gateway does this concern belong? | Follow the conceptual journey, inspect a stage, describe and trace a sample request. | Trace sends the message to the gateway guardrail dry run; it does not call a provider. Unknown runtime facts stay unknown. |
| Routing | Why would this request take this model-selection path? | Change a model/group and headers, inspect the simulated decision path, use the existing rehearsal tools. | The diagram uses configuration simulation, not a recorded provider execution. |

For example, investigate unexpected reuse by inspecting Cache in Canvas, opening Cache's
settings, then trying a reviewed threshold draft in Studio. To understand a group's model
selection, use Routing and inspect its conditions and strategy. Providers/Models remain the
registry; Requests and Analytics remain observation pages. These workspaces link that work
together rather than creating competing editors.

### Design changes

- Shared task navigation across all three pages explains their roles before any interaction.
- Studio replaces its decorative request illustration with a session panel showing actual
  setting and local-draft counts, plus the path from inspection to review and deployment.
- Canvas connects the nine existing stage cards, adds explanatory icons/questions, and opens
  a side inspector. Desktop and phone preserve the same logical/keyboard stage order.
- Routing leads with its interactive decision map, keeps the existing simulated topology,
  and adds moving strokes only on the computed highlighted path. Reset layout restores
  dragged nodes. All existing plain-text step explanations remain available.
- Both diagrams have pause controls and suppress signal motion for reduced-motion users.
  Labels distinguish conceptual flow and simulation from real traffic. The animations add
  no polling, timers, provider calls or configuration writes.

Verification is local to this dashboard worktree. No qualification host or gateway was
contacted, restarted or changed; the browser uses explicitly labeled sample data.

Validation for this follow-up: **712 dashboard tests passed across 64 files**, TypeScript,
ESLint and production build passed. Added regressions cover signals only on the computed
routing path, pause controls without sending a dry run, workspace identities, and session
counts reflecting real local drafts. After the final inspector snapshot/empty-state copy,
Canvas and rendered-charset checks and the production build were rerun. Existing Vite
chunk-size and future config-loader advisories remain.

Mock browser checks covered desktop layout, stage inspector opening/closing on desktop and
phone, and all three workspaces at 325 CSS pixels without main/document overflow. Computed
styles confirmed signal animation on selected routing cables and hidden moving strokes after
pause. Reduced-motion suppression was reviewed in CSS; no full accessibility audit is claimed.

## Capability review and operator workflow additions

The [coverage review](UI-COVERAGE-REVIEW.md) maps actual frontend/backend workflows, compares
five gateway products using official documentation, and prioritizes remaining product gaps.
This console does not expose every gateway function.

- Routing's **Create group** tab builds and reviews a local YAML fragment from the registry.
  Export does not apply configuration; merge, validation, restart and effective-state checks
  remain necessary. Review is invalidated on edits; unavailable registry reads block export.
- **Audit history** adds target/time filters, 50-event pagination and inspectable event details.
- **Budget trust** adds the recorded trust inventory and investigation guidance, without
  attestation or fence mutation. Recorded trust is distinct from current store availability.
- The original Pointsman branching-route mark is refined and installed in the shared sidebar /
  login wordmark and favicon, with light/dark variants and an exportable wordmark lockup.

Verification: 735 dashboard tests across 67 files, TypeScript, ESLint and production build.
Browser checks used the explicitly labeled mock preview, including group review, audit and
trust pages, with no document overflow at the narrow viewport. No qualification gateway,
remote server or provider was contacted. Real authenticated backend integration remains a
release check on a disposable instance. The build retains Vite's large-chunk advisory;
route-level code splitting is a performance follow-up, not silently suppressed here.

## Completed workflow implementation

The [implementation record](GAP-IMPLEMENTATION-PLAN.md) details the seven planned workflow
areas and release boundaries. Added pages provide first-request onboarding, login-account
controls, workspace memberships, reviewed configuration delivery/rollback, Jev setup and
evaluation imports, exact-request investigation, and evidence-based recovery attestation.
Studio drafts can now be carried into delivery review, and configuration coverage identifies
which projected settings support authoring.

Backend changes are limited to account safety and authorized provider-attempt reads. Global
administrator disables serialize; self-disable and removal of the last enabled global
administrator are rejected. Physical attempts correlate by internal request UUID and
organization after ledger authorization. No database migration or request-path change is
introduced. These changes are not deployed to the running qualification gateway.

### Final local verification

- Dashboard: **782 tests across 70 files**, all passed.
- TypeScript, ESLint, and production build: **passed**. The existing large-chunk build
  advisory remains (approximately 1.58 MB minified main JavaScript); it was not suppressed.
- Combined targeted backend run: **46 tests, zero failures/errors/skips**. This comprises
  38 behavioral tests and 8 documentation guards, all inventoried from the same final
  Surefire report directory. It is not the full backend estate.
- Backend classes: AdminApiIntegrationTest (13), ObserveRequestsApiTest (8),
  WorkspaceScopeSecurityTest (7), AdminAuthzGuardTest (1), AdminAccountSafetyTest (6),
  AdminAccountSafetyPostgresTest (1), TenancyRepositoryTest (2), ClaudeMdGuardTest (3),
  ConfigReferenceTest (5). The concurrent-admin test ran against a disposable local
  PostgreSQL 16 container, not H2 or a mocked repository.
- Generated repository map refreshed; configuration-reference generation made no change.
- Browser review used only the labeled mock preview at localhost:5182. Account, membership,
  request investigation, recovery, Jev, onboarding and delivery views were inspected;
  narrow-screen document overflow checks passed at 325 CSS pixels. Unrecorded and error
  states were kept distinct. Local API/component tests exercise confirmation, conflicts,
  authorization and mutation contracts; browser inspection is not a live gateway drill.

No SSH connection, server deployment, shared-store access, provider/classifier call, load
generation or running-gateway restart was performed. No remote push was made. The active
qualification run remains independent. Before shipping, integrate after that run is released,
run the merged backend estate, and rehearse deployment/rollback and recovery on a disposable
instance. Live Jev quality and operational recovery are not qualified by these UI tests.
