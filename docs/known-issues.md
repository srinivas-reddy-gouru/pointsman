# Known issues and settlement behavior

See [v1.0.0 known issues](limitations.md) for the current limitations and operator actions, and [cancellation and billing](cancellation-and-billing.md) for estimated charges and retries.

## Settlement of refused and interrupted requests (the current, tested contract)


- **A provider-refused synchronous request** (for example HTTP 400) records **zero** gateway usage cost. The attempt's
  provider usage is `UNKNOWN`: an error response establishes the HTTP outcome, not that the provider charged
  nothing.
- **A provider-refused or interrupted stream** keeps the **admitted prompt estimate** charged (`ESTIMATED`,
  `error_type` `settlement_unavailable`) whenever a send left or may have left. The attempt's provider usage is again
  `UNKNOWN`. This is a conservative settlement rule. It is not a measured provider
  charge.
- **Neither amount is an observed invoice amount.** Operator exports keep the distinction: `usage_events` carries
  `usage_provenance` (`OBSERVED`, `ESTIMATED` or `UNKNOWN`), and `provider_dispatches` keeps the attempt's own outcome
  with null cost and token values where usage is unknown.
- A request proven never sent (`NOT_SENT`) is refunded.


## Storage and recovery

A shared-host or storage failure can interrupt both replicas and their backing services. The healthy 24-hour qualification does not establish two-replica fault recovery under endurance or real-provider invoice accuracy. Preserve journals and follow [budget recovery](operating-notes.md#recovering-budget-trust-after-counter-store-loss) before reopening traffic.
