# A guided tour of the dashboard

[Documentation](../README.md) / Tutorials / Dashboard

The dashboard is where you connect models, give applications access, prepare
configuration changes and understand what happened to a request. You do not need
to learn the internal YAML names before using it. Start with the task you want to
complete, then open technical details when you need to automate or deploy it.

**All screenshots on this page show the built-in demo with sample data.** They are
screenshots of the real interface, not a connected production gateway. Model names,
counts, budgets and request records are illustrative. On your installation, available
pages and actions depend on your account's role, scope and enabled features.

## Open your console

After the [quickstart](README.md), open `http://localhost:3001` and sign in with your
operator account. This login is separate from the virtual key your application uses.
An administrator sees the broadest set of pages; tenant administrators and viewers
have more limited access. An empty page can mean there is no data in your scope yet.

The navigation follows four jobs:

| Area | Use it when you want to… |
|---|---|
| **Connect** | Add providers and models, issue API keys and send a first request. |
| **Control** | Set routing, budgets, guardrails and caching; prepare configuration changes. |
| **Observe** | Inspect requests, usage, failures and learning signals. |
| **Admin** | Organize people and scopes, manage login accounts and review audit history. |

Use **Find anything** to find a page and **Page guide** for help on the page you are
viewing. A demo banner means the displayed data is simulated. Do not use demo values
to assess your deployment's health or cost.

## 1. Connect a provider, then enable its models

A provider is an upstream service with an adapter, endpoint and credential reference.
A model is a callable entry associated with that provider. Registering a provider
does not automatically make every model at that vendor available.

![Provider cards with adapter, credential reference, enabled state and connection-test controls](../assets/dashboard/providers.png)

In **Connect → Providers**, add or configure the provider. Supply the credential in
the gateway's environment or secret system and reference it by the supported name;
your application's virtual key is not that credential. A missing-environment badge
means the gateway cannot resolve the reference. The screenshot intentionally shows
this state in the demo.

Use the provider's **Test** action and inspect its result before relying on it.
An enabled switch is a configuration state, not proof of current health. Testing a
real provider can contact that service; only perform it on the deployment you intend
to test.

Next open **Connect → Models**. Check the provider association, upstream model name,
capabilities, context limit and pricing before enabling a model. Incorrect metadata
can affect eligibility, context checks or cost estimates.

![Model inventory showing available models and their configured metadata](../assets/dashboard/models.png)

[Detailed provider and model setup](../how-to/add-a-provider-and-a-model.md) ·
[Provider credential rotation](../how-to/add-a-second-provider-key.md)

## 2. Give an application access and verify a request

**Connect → Get started** brings the first-request steps together: a provider, an
enabled model, a virtual key and a request that you can inspect.

![Get started checklist for connecting a provider, choosing models and verifying a request](../assets/dashboard/start.png)

1. Create the organization or workspace that will own the application's access.
2. Open **API keys** and issue a key for that scope. Set the model permissions and
   limits your application needs. Copy the full key when it is first shown.
3. Open **Playground**, choose an allowed model and send a small test prompt using
   the intended virtual key. On a connected deployment this is a real request and
   can incur provider charges.
4. Check the response's request ID, served provider/model and cache result. Find the
   same request in **Observe → Requests** before expanding your setup.

A login account lets a person use the console. A virtual key lets an application
call `/v1`. Creating one does not create the other.

[Key ownership and budgets](../how-to/issue-keys-and-set-budgets.md) ·
[Application API examples](../reference/client-api.md)

## 3. Give several models one routing name

A routing group lets your application request a stable name, such as `support-chat`,
while you control which eligible models can serve it. The group's strategy decides
how to choose among them. The default strategy for a group without an explicit
strategy is weighted-random; an editor can start with a different explicit selection,
so review the exported value.

![Routing group builder with a group name, strategy and candidate model selection](../assets/dashboard/routing.png)

In **Control → Routing → Create group**:

1. Choose a new group name and describe what it is for.
2. Select enabled candidate models and a strategy. Set weights or priority order
   where that strategy uses them.
3. Review the generated configuration, including any conditions and fallback.
4. Download the group draft and merge it with your existing deployment configuration.
5. Deploy and restart the gateway, then confirm the group appears in **Current
   settings** and test it with an authorized virtual key.

**Creating a group here prepares a local draft. It does not save a live group or
restart the gateway.** Export before leaving the page; drafts are not saved.
The routing rehearsal helps explain selection and fallback, but does not prove
provider availability, answer quality or a particular production traffic split.

Jev also needs classifier configuration and tenant opt-in. Choosing `jev` in a group
alone does not enable classification or authorize prompt export.

[Traffic splitting](../how-to/split-traffic-between-models.md) ·
[Strategies](../routing-strategies.md) · [Jev setup](../how-to/jev-routing.md)

## 4. Understand Studio, Canvas and Delivery

These pages answer different questions. They complement the dedicated provider,
guardrail and budget editors.

| Page | Question it answers | What it changes |
|---|---|---|
| **Configuration studio** | What is this setting, what is its current value, and what could I change? | Local drafts and exported partial configuration. No management writes from Studio. |
| **Canvas** | How do the gateway's controls relate to this kind of request? | A probe and explanatory view. Guardrail tracing calls the gateway's dry-run endpoint; it makes no model-provider call. |
| **Routing** | Which models are candidates, which strategy chooses, and what is the fallback? | Rehearsals and group configuration drafts, requiring deployment. |
| **Configuration delivery** | What did we intend to deploy, how would we roll it back, and does the gateway report the expected values? | Exported review/forward/rollback files and a comparison against a fresh configuration read. No deployment or restart. |
| **Dedicated editors** | How do I maintain providers, models, keys, limits or supported guardrail settings? | Successful authorized saves can update runtime records. Read each action and its scope before saving. |

### Studio: understand the setting before changing it

![Configuration Studio showing configuration areas and a local draft workflow](../assets/dashboard/studio.png)

Choose an area such as **Cache**, then a setting. Studio presents its purpose,
current value, available guidance and activation method. Technical details retain
the exact configuration key for operators who need it.

![Exact-cache capacity selected in Studio, with an example local draft of 12000 entries](../assets/dashboard/studio-setting.png)

For example, **Exact-cache capacity** is easier to discover than
`pointsman.cache.l1.max-size`. They name the same setting. The example draft above
changes the entry budget to 12,000; it is not a recommended sizing value. The cache
also has a weight budget, so increasing entries alone does not guarantee a larger
resident cache. See [operational limits](../reference/operational-limits.md).

Only supported scalar settings are editable here; complex or deployment-owned
values link to dedicated tools. Review the before/after values, units and activation
badge before export. Fetch the baseline again if the gateway has changed since you
started. Exported YAML is partial configuration, not a replacement for your full file.

### Canvas: explain a possible request path

![Canvas showing the conceptual stages of identity, permissions, capabilities, limits, guardrails, cache, routing, provider and learning](../assets/dashboard/canvas.png)

Select a stage to understand its role, or enter a model/group and sample prompt and
choose **Trace**. The view combines configuration-derived checks with a guardrail
dry run. Unknown results mean the page lacks the evidence to decide; they are not
successful checks.

The moving signals illustrate the conceptual flow. They are not live request traces
or timing measurements, and a cache hit or refusal can exit early. Use **Requests**
and **Investigate request** for evidence about an actual request. Tracing sends the
sample prompt to the gateway's guardrail dry-run endpoint, so use appropriate sample
content even though Canvas does not call a model provider.

### Delivery: carry a change through deployment

![Configuration delivery workspace for a reviewed change and its activation method](../assets/dashboard/delivery.png)

Export a reviewed package with baseline and proposed values, apply it through your
normal deployment process, then use Delivery's comparison against a fresh read.
Review the rollback values before a rollout. A matching comparison confirms the
reported settings; it does not replace readiness checks or a functional request.
The page requires a gateway administrator.

[Configuration workflow and examples](../how-to/configure-pointsman.md)

## 5. Find out what happened to a request

![Requests workspace showing sample request records and investigation controls](../assets/dashboard/requests.png)

Start with the `X-Request-ID` from the application response. **Observe → Requests**
lets you inspect available records; **Investigate request** helps correlate the
request with its routing and accounting evidence. Look at the requested name and
served model separately, then check cache state, latency, usage and refusals.

**Overview** and **Analytics** show broader patterns. **Budget usage** focuses on
spending, while **Budget trust** and **Budget recovery** address whether counters
can be trusted after a failure. Recovery is an operator procedure requiring evidence;
it is not a button to reset spending so refused requests start working again.

Learning pages help inspect outcomes and policy state when those features are in use.
A preferred model in a learned policy does not by itself prove its answers are correct.

[Diagnose a request](../how-to/diagnose-a-request.md) ·
[Response headers](../reference/response-headers.md) ·
[Operational recovery](../operating-notes.md)

## Where to find the other tasks

| Task | Dashboard page | Read next |
|---|---|---|
| Discover model metadata or import supported configuration | Model catalog, Import | [Provider setup](../how-to/add-a-provider-and-a-model.md) |
| Control spending and rate limits | Budgets & limits, API keys | [Limits and budgets](../gateway-controls.md) |
| Check or enforce a content rule | Guardrails, Guardrail health | [Guardrail guide](../how-to/write-and-enforce-a-guardrail.md) |
| Understand answer reuse | Cache | [Cache tuning](../how-to/tune-the-semantic-cache.md) |
| Configure external task classification | Jev setup | [Jev guide](../how-to/jev-routing.md) |
| Inspect learning and exploration | Learning, Belief state, Convergence | [Outcome learning](../how-to/turn-on-outcome-learning.md) |
| Organize teams and their access | Organizations, Scope tree, Onboard people, Set up an organization | [Team hierarchy](../how-to/build-a-team-hierarchy.md) |
| Manage console identities and workspace access | Login accounts, Workspace members | [Authentication and tenancy](../auth-and-tenancy.md) |
| Check administrative changes | Audit history | [Admin API](../reference/admin-api.md) |

For scripted administration, use the [admin API](../reference/admin-api.md).
For an application's model calls, use the separate [client API](../reference/client-api.md).

See [Dashboard configuration ownership](../reference/dashboard-configuration.md) for conditional registry edits, Jev partial deployment drafts, operational observations and intentional API/deployment-only scope.
