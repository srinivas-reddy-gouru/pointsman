# Two gateways, shared state: the deployment choices

A second gateway helps distribute request processing. It does not, by itself, make the whole system highly available. If both gateways depend on the same host, disk, proxy and database, those shared components can still stop both at once.

We chose a two-replica release profile with explicit state ownership and tested it through the release proxy. This gives users an exercised multi-instance configuration while keeping the untested failure domains visible.

<div class="architecture-context">Engineering story · v1 topology · Multi-instance is not multi-region HA</div>

## Draw the failure boundary around the host

Start with two rectangles labelled gateway A and gateway B. It is easy to call that high availability until we draw the host around both and add the proxy, database and disk inside the same boundary. A process failure and a host failure are different events. Our qualified profile tests multiple gateway processes and their shared state; it does not prove that service survives losing the machine beneath them.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="deployment-failure-domains.svg" alt="Qualified topology: the release proxy, two gateway replicas, separate journal paths and shared PostgreSQL, counter Redis, cache Redis and learner live within one host failure boundary. External simulated providers were used in qualification." loading="lazy" />
</div>

*The outer boundary is the central fact. Additional gateway processes distribute work but do not remove shared proxy, store or host dependencies.*

High availability is a requirement stated against specific failures: which component may disappear, how quickly service must recover, and how much data loss is acceptable. Before moving this topology to several hosts, those answers must cover the shared services as well as gateways. For money controls, a replica that can answer HTTP but cannot establish the budget authority is not a healthy replacement for capped traffic.

### Cancellation crossed more than one connection

Our proxy preparation exposed a behavior that direct gateway tests did not predict. In a short-stream exercise, all 4,800 client-cancelled streams through the proxy completed upstream, while many direct streams stopped early. The result does not establish the exact internal cause, but it establishes the application-visible boundary: closing the client side is not proof that provider work stopped.

<div class="architecture-figure" tabindex="0" role="region" aria-label="Scrollable architecture diagram">
<img src="proxy-cancellation-boundaries.svg" alt="Cancellation boundaries: the client-to-proxy connection can close before the proxy-to-gateway and gateway-to-provider work ends. Short proxied streams in the recorded exercise completed upstream. Accounting follows observed or estimated provider work, not only the client socket." loading="lazy" />
</div>

*The timeline illustrates separate connections, not measured propagation delays. The long-stream case has its own unqualified estimate boundary.*

A load balancer also changes feedback and browser-session behavior. Signed decision receipts let feedback be attributed on a different gateway, but administrative sessions remain local in the supported profile. These are separate state problems; sticky routing may mask one without solving shared budget correctness or journal ownership.

<details><summary>Why a replica count is not a capacity promise</summary><p>Adding a replica can increase local request-processing capacity while leaving a shared Redis, database, learner or provider as the binding limit. It also duplicates local warm state and some background work. Measure both per-replica pressure and shared dependencies before extrapolating from one instance. The accepted fifty requests per second was the total offered workload, not fifty per replica and not a measured maximum.</p></details>


### Watch the message order

The diagrams explain structure and decisions. Use this sequence to follow the exchanges between participants; its steps are a conceptual walkthrough rather than a trace of every execution mode.

<div data-pointsman-flow="deployment"></div>

<span id="design-decisions"></span>

## Why a proxy in front of two replicas

The release proxy balances requests across healthy gateways using the candidate's own configuration. Testing only by calling two gateway ports directly would miss proxy behavior, including connection lifetime and cancellation propagation. Our final qualification constrained generated inference traffic to the proxy and checked that direct replica attempts stayed at zero.

The proxy is not an inference retry engine. Its retry setting avoids blindly replaying a request whose upstream outcome may already be uncertain. Once response bytes have been delivered, moving that stream to another replica would not reconstruct its state.

| State | Where it lives | Consequence of adding a gateway |
|---|---|---|
| Active requests, L1 exact cache and local routing parameters | Each gateway process | Capacity and warm state are local |
| Usage journal and epoch ownership | Dedicated replica journal path | Never share one writable journal directory |
| Identities, ledger and reservation manifests | Shared PostgreSQL | Both replicas see the same durable authority |
| Budget/rate counters | Shared Redis counter service | An allowance is shared rather than multiplied |
| Semantic response entries | Shared cache Redis | Cache reuse can cross replicas within scope |
| Learned posterior state | One learner worker and its store | Two gateway reporters do not imply two learner writers |

## Single instance, multi-instance and high availability

A single instance is easier to operate and useful for development. Two instances exercise shared limits, identities and accounting while distributing compute. High availability requires more: surviving a defined component failure with a specified recovery time and acceptable data loss.

The qualified profile places its replicas and services on one host. It therefore does not establish host, disk or regional failover. Moving PostgreSQL and Redis onto replicated services would change latency, failure and restore behavior; simply adding replicas to a diagram is not a qualification of that design.

Administrative browser sessions are also distinct from application identity. The supported session behavior may require re-login after a replica change. Application virtual keys resolve through shared identity state, but that does not turn browser sessions into a shared store.

## Why we do not claim active-active multi-region

A regional response cache can tolerate missed reuse. A regional budget cannot independently authorize the same remaining funds without a coordination rule. A future multi-region design must choose between a common admission authority, allocated regional budgets or another explicit consistency protocol. It also needs data-residency, key-revocation and journal-recovery rules.

Network partitions make that choice visible. Refusing new spend preserves a hard shared ceiling but reduces availability; permitting isolated regions to spend requires bounded allocations and later reconciliation. v1 does not hide that tradeoff behind the phrase “distributed cache.”

## What the proxy changed in our tests

A short-stream cancellation test showed that all 4,800 cancelled streams through the proxy completed upstream, whereas many direct requests stopped earlier. The gateway cannot promise to learn about client cancellation immediately. Completed upstream work can still be charged.

A separate synthetic long-stream probe exposed an estimate boundary; the 24-hour proxy workload did not exercise long-stream estimated settlement. The accepted run therefore does not erase that limitation. Read [cancellation and billing](../cancellation-and-billing.md) before choosing application timeouts or retry behavior.

## What we qualified

The accepted 24-hour workload ran at 50 RPS total, roughly 25 per gateway, against simulated providers. It recorded zero UNKNOWN dispatches and clean accounting. Every replica's resource policy was checked separately: peak memory was 1,540.5 MiB and 1,571.8 MiB. A fleet average was not allowed to conceal an unhealthy replica.

These results establish the documented workload, not a throughput ceiling or a two-replica fault-survival guarantee. The exact [supported settings](../supported-topology.md) matter: local intake, waiting slots, I/O concurrency and memory limits are not one global fleet capacity number.

## Inspect the topology you actually launched

### Pointsman deployment checks

Use the [deployment guide](../how-to/deploy.md) and the exact release profile. Before sending traffic, inspect the running container identities and mount ownership. This read-only inventory is intentionally independent of a particular Compose filename; select your known project rather than operating on unrelated containers.

```bash
docker ps --filter "label=com.docker.compose.project=$POINTSMAN_PROJECT" \
  --format 'table {{.Names}}	{{.Image}}	{{.Status}}'
docker inspect "$GATEWAY_A_CONTAINER" "$GATEWAY_B_CONTAINER" \
  --format '{{.Name}} {{json .Mounts}}'
```

Confirm the configured images, separate writable journal paths, shared counter authority and intended proxy entry. Keep returned paths private. Inspecting mounts is not a failover test; it checks that a deployment matches the design you intend to test.

For a cancellation experiment, use a disposable long-running mock response and record client, proxy, gateway and provider observations. Include actual usage or the fallback estimate. Do not use “the client disconnected” as the assertion that the provider was cancelled.

### A failure-domain worksheet for another deployment

| Failure to design for | Necessary questions |
|---|---|
| Gateway process stops | How are health, active streams, journal ownership and local sessions handled? |
| Proxy stops | What routes clients to a surviving entry point without replaying uncertain requests? |
| Shared counter or database is unavailable | Which operations refuse, and what evidence permits recovery? |
| Whole host is lost | Where are independent durable copies, and who owns recovery? |
| Region becomes isolated | What spend may each region authorize, and how is stale identity or policy handled? |

Do not mark a row supported because its boxes exist in a proposed diagram. Specify the expected behavior, run a bounded test with independent observations, and retain the result—including failures. Future multi-region cache designs and global budget coordination remain distinct decisions.


## What we plan to improve

We plan capacity guidance that reports each replica and each shared dependency separately. The next HA design needs explicit failure domains, shared-service recovery, session behavior and a fault matrix before it can become a supported topology. Multi-region admission and long-stream cancellation coverage remain separate work items. A successful healthy run should guide those experiments, not replace them.

Continue with [durable accounting](durable-accounting.md), [multi-instance operation](../multi-instance.md) and [deployment and rollback](../how-to/deploy.md).
