# Performance and qualification scope

Pointsman v1.0.0 passed a 24-hour qualification with two replicas behind its release proxy on one Linux host and simulated providers.

| Measure | Qualified workload |
|---|---|
| Rate | 50 requests per second in total, about 25 per replica |
| Requests | 4,326,001 |
| Provider attempts | 3,677,111; zero UNKNOWN outcomes |
| Accounting | Reconciled, with zero violations and zero unexplained outcomes |
| Latency | Every workload cohort within its registered bound in every window |
| Peak gateway memory | 1,540.5 MiB and 1,571.8 MiB, each inside its resource policy |

See [release status](release-status.md) and [supported topology and settings](supported-topology.md) for the exact scope. Older development benchmarks are not measurements of this release and are not included here.

## Measure your own capacity

The qualified rate is not a capacity ceiling or a recommended setting for every machine. Provider latency, prompt size, streaming duration, cache hit rate, disk flush latency, CPU and memory all change the number of requests a deployment can safely keep in flight.

Begin with the documented profile in an isolated environment. Measure queue depth, active requests, latency tails, provider errors, journal pending work, disk space, memory and cache failures while increasing representative load gradually. Include cancellations and recovery after bursts. Keep a margin below the first sustained saturation point, and repeat the selected workload to check stability.

Preserve durable accounting and streaming semantics while tuning. Increasing queues or timeouts can hide saturation and increase recovery time; it does not create more capacity. Do not disable journal durability or budget fail-closed controls to improve a benchmark.

Read the [configuration reference](reference/configuration.md), [operational limits](reference/operational-limits.md) and [known limitations](limitations.md). Maximum throughput, host failure tolerance and arbitrary hardware profiles are not established by the qualification.
