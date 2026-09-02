# How-to guides

**Task-shaped: you already know what you want, and this tells you how.** If you are still working
out what you want, read an explanation page instead; if you know the name of the setting and want
its default, that is [reference](../reference/).

Every command in these guides was run against a live gateway while the guide was written. That is
not a style choice - the first draft of the response-header reference was written from the code
alone and was wrong twice, and running it is what found both.

- [Add a provider and a model](add-a-provider-and-a-model.md) - any OpenAI-compatible vendor as
  a database row: create disabled, probe, enable, prove a request landed there.
- [Add a second key to a provider, and rotate one](add-a-second-provider-key.md) - a sibling
  credential, the ledger proof of which key paid, a rotation with a stream in flight, a per-key
  ceiling, and every refusal the door makes.
- [Build a team hierarchy](build-a-team-hierarchy.md) - an authored team scope, a correctly
  caged team admin, a key homed at the team, and a budget whose binding the server names.
- [Issue a key and give it a budget](issue-keys-and-set-budgets.md) - the admin login dance, an
  organisation, a monthly cap, and a key that draws on it.
- [Send some of your traffic to a different model](split-traffic-between-models.md) - canary
  deploys, A/B tests and gradual migrations, which are the same mechanism with different numbers.
- [Turn on outcome learning](turn-on-outcome-learning.md) - the bandit strategy: decision ids,
  reporting how answers turned out, and reading the belief surface while it learns.
- [Write and enforce a guardrail](write-and-enforce-a-guardrail.md) - dry-run against sample
  text, watch in monitor mode, then enforce; including the misconfigurations made writing it.
- [Tune the semantic cache](tune-the-semantic-cache.md) - the similarity threshold, the evidence
  to tune it from, and what the cache refuses to do.
- [Work out what happened to a request](diagnose-a-request.md) - from a request id, or from the
  queryable record when you do not have one.
