# Clean-refusal explanation v1

Fast-refusal addendum (9 Nov 2026): a `manifest_unrecorded` refusal (the reservation manifest could not record the
reservation; PREPARE failed) is a clean pre-send refusal whose PostgreSQL reservation rows were never written, so its
proof expects none; the Redis-side reserve release is the counter reconciler's to verify, as before.

This supplemental checker explains requests deliberately refused before accounting admission. It never changes
L1, a historical receipt or an endurance verdict. A measured 503 is still an availability failure. Run the existing
accounting reconciler as well; this checker is not a substitute for amounts, ledger/counter equality or AD7's other rules.

Enable `pointsman.usage.refusal-evidence.enabled=true` only when collecting this evidence. After the typed refusal,
no-provider-obligation decision and cleanup return, the controller offers a bounded record to memory. A virtual thread
logs `clean_refusal_v1 boot=... sequence=... request_id=... reason=... path=... status=... cleanup_returned=true`.
It includes no prompt, credential or response payload. The queue defaults to 4096 entries. Overflow, shutdown loss,
sink failure and emitted/offered counts are visible under `gateway.journal.refusal.evidence`; identities are never
metric labels. A log sink may buffer or lose a record even after emission. A process crash may lose the queue.
Only a captured record counts; counters or a clean shutdown cannot replace a missing record.

`cleanup_returned` attests that the cleanup call returned, not that the database and Redis are proved released.
In particular, `RELEASED` can be a pending release intent. The checker additionally requires `apply_status=released`,
no settlement amount, no charge, no dispatch and complete provider-side capture. The existing counter reconciler
must independently verify the applied release. Missing proof stays unexplained after restart.

Run `python3 load-test/clean_refusals_v1.py sealed-export.json`. Input schema is `pointsman.clean-refusal-check.v1`.
The export producer must verify hashes and completeness before asserting coverage. Preserve those manifests beside
the result; the checker cannot authenticate a producer's completeness attestation or reconstruct missing capture.

Required tables:

- `clients`: canonical `request_id`, integer `status`, `error_code`, and `expected_reservation_rules` from the declared
  workload/profile. The latter must be nonempty and unique for this version; unbudgeted/ambiguous coverage stays unexplained.
- `proofs`: parsed log fields `version` (1), `boot`, `sequence`, `request_id`, `reason`, `path`, `status`, `cleanup_returned`.
- `usage`, `charges`: complete rows joined to `request_id`. Preserve unmappable database rows as export failures;
  never silently drop them during a join.
- `reservations`: `request_id`, `rule_id`, `state`, `apply_status`, `settled_micros` (explicit null or integer).
- `dispatches`: `request_id` and `dispatch_id` for every physical dispatch, including failed/uncertain attempts.
- `provider_receipts`: every observed `dispatch_id`, with mandatory complete capture. Duplicate or unmapped physical
  sends invalidate absence proofs globally. Provider sends without the required dispatch header fail export coverage.

Required coverage fields are `client_complete`, `provider_complete`, `database_snapshot_after_drain`, and
`evidence_sealed`, all true. Unknown identities, duplicate client/proof identities, contradictory usage/charges/dispatch,
pending releases, missing rules and malformed proof fail closed. A served request missing its usage row remains a gap.

Output lists explained clean refusals separately from unexplained requests and contradictions, and always sets
`availability_waiver=false`. A new-version AD7 adapter may subtract only these independently proven refusal IDs from
the missing-group-row set. It must still run all original served/accounted checks and L1 unchanged. No existing
frozen checker is modified by this helper. The integrated export/AD7 adapter still needs validation before qualification.
