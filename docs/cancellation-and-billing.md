# Pointsman v1.0.0: cancellation and billing guidance

**Short version:**
- Pointsman's spend figures are the gateway's own accounting. They are not provider invoices.
- A cancelled stream is charged an ESTIMATE.
- Reconcile against your providers' bills before you rely on the figures for money.

## How each outcome is recorded

Every usage row carries `usage_provenance`. Every provider attempt keeps its own outcome in `provider_dispatches`.

| Outcome | Gateway charge | Provenance |
|---|---|---|
| Completed request or stream with provider usage | The provider-reported usage, priced by the gateway | OBSERVED |
| Cancelled stream | The output that reached the gateway's accumulator before the cancel took effect, estimated as characters divided by `pointsman.estimate.chars-per-token`, default 4 | ESTIMATED |
| Provider-refused or interrupted stream, where a send left or may have left | The admitted prompt estimate is kept, as a deliberate conservative choice | ESTIMATED, error type `settlement_unavailable`; the attempt's provider usage is UNKNOWN |
| Provider-refused synchronous request, for example HTTP 400 | Zero gateway cost | The attempt's provider usage is UNKNOWN |
| Request proven never sent | Refunded | NOT_SENT |
| Served from cache | A free cache row; no provider attempt | Not a provider charge |

**ESTIMATED and UNKNOWN amounts are not measurements of what a provider bills.**

## Cancelled streams

**What was tested.** Synthetic trials used a stub provider writing a 4-character chunk every 50 ms, with 140 cancels in total, direct and behind the release proxy. In every trial:
- the gateway's estimate was 2 chunks below what the stub wrote;
- one of those two chunks had reached the gateway host and was acknowledged at the TCP level, but was not counted;
- the estimate was never above the provider-written output.

These numbers hold only for that stub, chunk size, interval and timing.

**What was not tested.**
- Real-provider bills for cancelled streams.
- The direction of the gap at a real provider. It may be larger or smaller, and its sign is not established.
- Cancelled long streams in the 24-hour qualification. Its cancelled streams were short and completed before the cancel took effect, so they were charged OBSERVED. Its long streams ran to completion.

**Timing.**
- Behind the release proxy, the gateway closed its provider connection 0.55 to 0.86 s after the client closed.
- Direct, it closed 0.10 to 0.15 s after.
- A provider can keep generating during that window. Pointsman cannot see or charge output it never received.

## How budgets stay protected

- **Reservations bound admission.** Each request reserves the upper bound for its maximum output before it is sent. In the cancel trials, the reservations were larger than the provider-written output every time, then settled to the estimate.
- **Set `max_tokens`.** It bounds the reservation, and with it the worst case a cancelled stream can hold against a budget.
- **Budgets are gateway accounting.** A budget limits what the gateway admits. It does not guarantee the provider bill will match.

## What operators should do

1. **Reconcile with providers.** Compare provider invoices to the OBSERVED rows. Treat ESTIMATED and UNKNOWN rows as a range, not a number.
2. **Expect cancelled streams to under-count.** In the trials the estimate was below provider output. If you re-bill customers from gateway figures, decide how to handle that margin, and do not assume its size.
3. **Alert on UNKNOWN growth.** In the qualification, UNKNOWN dispatches were 0. On real traffic, a rise means outcomes the gateway could not establish.
4. **Do not retry blindly after an ambiguous outcome.** Clients should follow the `upstream_outcome_unknown` guidance in the client API reference. The release proxy never replays a send.
5. **Keep the journal volumes until recovery completes.** After a crash, UNKNOWN outcomes and their reservations are evidence for reconciliation. Do not clear them to make readiness turn green.

## Known gap

- **The gap:** counting the TCP-acknowledged chunk would move the estimate closer to provider output.
- **Why it is not fixed in v1:** that change touches the streaming path that architectural invariant 3 protects, and would need a new candidate and re-qualification.
- **Status:** recorded as known issue KI-V1-3 in [KNOWN-ISSUES-v1.0.0](limitations.md).

## References

- The settlement contract: `docs/known-issues.md`, section "Settlement of refused and interrupted requests".
- Client retry guidance: `docs/reference/client-api.md`.
- The v1.0.0 qualification scope: [RELEASE-NOTES-v1.0.0](release-status.md).
