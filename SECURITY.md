# Security policy

Pointsman sits in front of your models, which means it holds provider credentials, sees every
prompt, and decides what reaches whom. A vulnerability here is not a bug in an application; it is
a bug in the thing several applications trust. Reports are welcome and will be taken seriously.

## Reporting a vulnerability

**Please do not open a public issue for a security problem.**

Use GitHub's **private vulnerability reporting** on this repository (Security tab -> Report a
vulnerability). It creates a private thread with the maintainer and needs no email exchange.

**There is no email fallback, deliberately.** Private reporting is the whole channel. An address
that forwards to one person's inbox is a worse route than a thread the repository itself owns, and
a contact line nobody watches is worse than an honest absence.

This is a solo-maintained pre-1.0 project. Expect an acknowledgement within a few days rather
than within hours, and expect the fix to arrive as a normal commit with a test that reddens
without it, because that is how everything else here is fixed.

## What is in scope

Anything that lets a caller reach a model, a key, a tenant, or a budget it was not granted:

- bypassing the effective allow-set, the capability gate, or a limit rule
- reading another tenant's cached response, usage, or identity
- extracting a provider credential, a key hash, or the pepper
- forging or replaying a virtual key
- crashing the gateway from an unauthenticated request

## What is known and not a vulnerability

These are documented in [`docs/security.md`](docs/security.md) and
[`docs/known-issues.md`](docs/known-issues.md). Reporting them is not wasted effort, but they are
already recorded:

- **An ADMIN can read and change the control plane.** That is what the role is. The audit trail is
  the mitigation, and it is detection rather than prevention.
- **A secret pasted into a provider's `extra_headers` under an unlisted name** reaches the
  provider row and the data-plane snapshot as plaintext. Credential-shaped names are refused and
  the audit trail never receives header values, but a name-based refusal cannot see every name.
  Use `credential_ref`. The structural fix (`env:` indirection on header values) is filed.
- **Guardrails are rule-based**, so regex false negatives are expected. A guardrail is not a
  security boundary.
- **Single-instance assumptions** remain in places: circuit-breaker state is per-instance, and the
  policy service must run single-worker while decision correlation is process-local.

## Supported versions

Pre-1.0: only the tip of `main` is supported. There are no backports yet.
