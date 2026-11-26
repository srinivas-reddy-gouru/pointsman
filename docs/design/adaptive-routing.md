# Routing and adaptive selection design

Choosing the cheapest model by its advertised token price is not necessarily choosing the cheapest successful answer. One deployment may be more verbose, benefit from prompt-cache discounts or fail more often. Equally, a fast answer is not automatically a good answer. Those differences shaped Pointsman's routing design.

We first determine which deployments are permitted, then select inside that set. Core cost-only and balanced Thompson sampling are **stable, opt-in routing modes**; weighted-random remains the default. Stability describes the supported mechanism, not a promise that adaptation improves every workload.

<div class="architecture-context">Engineering story · v1 implementation · Future work is labelled separately</div>

## A router needs a permitted set before it needs a score

Suppose a team offers three deployments: one cheap but occasionally unavailable, one fast but expensive, and one with a larger context window. A ranking over all three is meaningless if the caller cannot use one of them or the prompt does not fit. Pointsman first establishes an eligible set and only then asks a selection strategy to choose. The strategy is not an alternative authorization engine.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="routing-selection-funnel.svg" alt="Routing funnel: registry resolution narrows candidates by permissions, capabilities, context, availability and applicable controls. Weighted-random or an opted-in adaptive strategy chooses only inside the remaining set. Later attempts reapply their constraints." loading="lazy" />
</div>

*A high reward cannot restore a model removed by permissions or request constraints. Fallback is another governed attempt, not a tunnel around the funnel.*

### What Thompson sampling contributes

A static weighted split follows weights supplied by the operator. Thompson sampling instead samples from beliefs about the candidates, so uncertainty can cause exploration as well as favoring an apparently strong option. If a deployment has little evidence, we should not confuse a confident-looking dashboard rank with established performance. Priors, traffic mix and feedback coverage affect what the learner can know.

The stable core has two objectives that should not be conflated. Cost-only routing learns locally about priced cost per completed call and operational completion. Balanced routing uses the separate learner and a blend of available outcome signals. Neither can discover that an answer was useful merely from its HTTP status. Explicit ratings supply a different kind of evidence; optional judges and quality-guarded extensions remain separate experimental features.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="routing-learning-boundary.svg" alt="Learning boundary: gateway selection reads local state; outcomes move through a bounded asynchronous reporter to the learner, and versioned snapshots return by polling. Cost-only state stays in the gateway. Billing follows its own durable path." loading="lazy" />
</div>

*The asynchronous loop changes future choices. It does not postpone the accounting obligation for the request that produced the observation.*

## Why feedback had to survive a replica change

Our development history records a multi-instance problem that a single-gateway test could not reveal. The deciding gateway kept a recent-decision memo in its own memory. A later rating sent through a balancer could reach another gateway, which had no memo for that decision. The rating's validity depended on which process happened to receive it.

We added a signed decision receipt that carries attributable decision context, bound to the submitting key and the applicable validity window. A different replica can validate that receipt and attribute the feedback without inventing a local decision. The receipt is signed, not encrypted: it is evidence of integrity and ownership, not a way to hide its fields. The local memo remains useful when present.

This fixes a correlation problem, not the statistical problem of selective ratings. Users who rate may differ from users who do not; one model may receive harder prompts. A reliable receipt is necessary for attributable learning, but does not by itself make an observational comparison causal.


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="adaptive-routing"></div>

<span id="design-decisions"></span>

## Why selection stays local

A synchronous learner call on every routing decision would add latency and make learner availability part of inference availability. Balanced routing instead samples gateway-local parameters and receives refreshed snapshots. Cost-only adaptation stays in the gateway entirely. Both choices trade immediate fleet-wide learning for a shorter request path.

Static routing remains useful: it is predictable, easy to reproduce and a sensible baseline. A bandit explores alternatives and learns from observations, so cold start, feedback quality and traffic mix matter. We keep the modes opt-in so operators can select an objective deliberately.

### Operational reward is not answer quality

Latency, completion and priced usage are directly observable. They do not reveal whether an answer solved the user's problem. Ratings or configured judges provide a separate quality signal; without it, a cost or speed improvement must not be advertised as preserved answer quality. Experimental LinTS, quality-guarded policies, judges and cascades are separate from the stable core.

### Retries need their own correctness rule

A transport failure may mean “not sent,” “received without a reply,” or an unknown outcome. We stop automatic resend on ambiguous outcomes instead of assuming no provider work happened. A client SDK can still retry the returned error, so application retry guidance remains part of the contract. Once live stream bytes are delivered, switching providers cannot transparently repair that stream.

## Resolution before selection

Resolve a concrete model, group, semantic group or configured fallback using the request's pinned registry snapshot and resolution policy. Narrow candidates by effective model access, capabilities, context fit, request controls, availability and applicable constraints. Provider credential pools select among configured members without turning each API key into a distinct model.

Selection then applies the group's strategy. Weighted-random is the default. Static priority, cost, latency or other configured strategies are distinct from adaptive bandit behavior. A lower static list price does not itself constitute learned cost efficiency.

## Three learning designs

| Mode | Objective and state | What it does not prove |
|---|---|---|
| Balanced bandit / optional LinTS | Gateway samples local parameters; the Python policy service learns from asynchronous observations and publishes snapshots | A completed answer is not a quality label; blended reward does not guarantee minimum cost |
| Bandit group with `objective: cost` | In-process cost sampler estimates cost per completed call from priced usage and operational success; scoped per deployment | No Python learner or quality labels on this path; state resets on process restart |
| Quality-guarded profile | A published policy first defines qualified candidates or its declared baseline; selection runs inside that set | Quality evidence has scope, age, rubric and version limits; it is not universal correctness |

Cost-only and balanced Thompson bandit routing are stable and opt-in. LinTS and quality-guarded routing remain experimental and opt-in. A quality profile may select by price, balanced bandit or cost adaptation as configured. Its boundary constrains every fallback. If no eligible qualified candidate or permitted baseline remains, it refuses instead of quietly choosing an arbitrary model.

## How balanced learning works

The gateway samples a local posterior rather than synchronously calling `/policy/decide`. Decision records bind the candidate set, selected arm, parameters version, provenance and available selection-probability information. A posterior draw must not be reported as a known marginal propensity when it is not one.

Observed completion/failure and eligible late feedback become self-describing reward events. Cost, latency and length are operational signals. Application ratings or configured judges supply a separate quality signal. Without one, optimizing the reward is not evidence that answers improved. Cache hits do not become fresh provider observations simply because they were served successfully.

Uniform priors represent cold start or a missing learned key; a last usable snapshot can continue serving during a learner outage. Provenance and metrics distinguish learned, prior and fallback behavior. An unexpected strategy failure can use the defined fallback strategy; it must not manufacture a learned decision identifier.

## Cost and direct observations

The cost sampler combines observed usage relative to registry prices with operational completion probability. It can adapt to verbosity, provider prompt-cache pricing and reliability; those quantities remain estimates from reported usage, not invoice reconciliation. Its statistical exploration differs from the balanced path's exploration policy.

Direct concrete-model traffic does not train groups by default. The explicit `learn-from-direct: observe` mode contributes operational observations to eligible groups. It does not attach quality ratings to direct requests or bypass selection-bias concerns: callers may send harder prompts to one model.

## Attempts, fallback and streaming

An attempt pins the deployment, credential, registry/generation and request contract used to serve it. Failures are classified before deciding whether to retry the same deployment or use the bounded fallback ladder. Availability, permissions, context, quality constraints and model-dependent budget checks still apply on later hops.

A provider 429 can cool the relevant credential member; it is not the same event as a provider transport failure. Once live stream bytes are delivered, transparent replay or switching models would corrupt the response contract. Treat an interrupted stream as a terminal outcome, preserve incurred usage and follow the documented SSE behavior.

## What to inspect

Check requested versus served model, decision provenance, prior/snapshot age, fallback reason, reward delivery failures and actual learner receipts. For quality policies, also check evidence validity, policy expiry and baseline use. Measure an objective against a suitable baseline; adaptive does not mean better by definition. The retained live comparison did not establish an adaptive advantage, and the release makes no quality-preserving savings claim.

Implementation anchors: `routing/ModelResolver`, `ModelRouter`, `RouteFilterChain`, `AttemptBinding`, `FallbackLadder`, `routing/bandit/BanditStrategy`, `DirectRequestLearning`, `quality/routing/QualityCostSelector` and the quality-policy selector. Continue with [policy service](policy-service.md), [routing strategies](../routing-strategies.md), [outcome-learning setup](../how-to/turn-on-outcome-learning.md) and [quality-guarded setup](../how-to/quality-guarded-routing.md).

## What we validated

We tested learning behavior with controlled providers and compared decisions with recorded outcomes. During two-replica preparation, a collector initially compared one replica's learner updates with the whole fleet's ledger. We corrected the observation boundary: each replica must be judged against the traffic it actually served, without averaging away a failure.

The final two-replica qualification passed its registered learning checks, with all provider attempts reconciled. It used simulated providers; it did not establish general model-quality gains, invoice savings or the same results on every prompt distribution. Core bandit stability should be read alongside that evidence boundary. [Release scope](../release-status.md) · [Routing configuration](../routing-strategies.md)

## Run a useful routing experiment

### Pointsman setup and observation

Use the [outcome-learning guide](../how-to/turn-on-outcome-learning.md) to configure a test group and enable the supported mode. Keep the default weighted-random group as a comparison, and begin with simulated providers whose latency and completion behavior you control. Record the candidate set and objective before sending traffic; do not change the reward halfway through a comparison and report it as one experiment.

A request to an existing test group uses the ordinary chat endpoint. This can incur provider charges if the group points at real providers; the example is intended for your mock-provider environment.

```bash
curl -sS -D - "$POINTSMAN_URL/v1/chat/completions" \
  -H "Authorization: Bearer $POINTSMAN_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"chat-tier","messages":[{"role":"user","content":"Say hello in one sentence."}],"stream":false}'
```

Keep the served-model headers and, when present, the decision ID and signed receipt. A cache hit or a non-bandit path is not a new learned provider choice. For two replicas, record each replica's traffic as well as fleet totals; our earlier one-replica collector compared with a fleet ledger produced the wrong learning verdict.

### Evaluation worksheet for any adaptive router

| Question | Evidence to retain | What would be an overclaim? |
|---|---|---|
| Did it choose only permitted models? | Candidate set and served deployment | Assuming the winning score establishes permission |
| Did cost per completed call improve? | Actual usage, prices, failures and baseline | Comparing only advertised token prices |
| Did answer quality remain acceptable? | Representative labels and their coverage | Treating a 200 as a quality label |
| Did it recover when conditions changed? | Time-ordered decisions and snapshot versions | Pooling the whole run and hiding the transition |
| Were observations applied? | Reporter outcomes and learner receipts | Counting an enqueue as durable training |

For your own implementation, keep decision context immutable when the request is served. A late rating must refer to that context, not whatever model registry or reward definition is current when the rating arrives. This also makes revisions and withdrawals explainable instead of counting every update as a new independent vote.


## What we plan to improve

We plan clearer objective-level dashboards: snapshot age, exploration, successful cost, feedback coverage and comparisons with a static baseline. Longer-lived cost state and better feedback delivery are design areas to evaluate. Any quality or savings claim needs representative evaluation data in addition to operational qualification.
