# How-to guides

**Task-shaped: you already know what you want, and this tells you how.** If you are still working
out what you want, read an explanation page instead; if you know the name of the setting and want
its default, that is [reference](../reference/).

Every command in these guides was run against a live gateway while the guide was written. That is
not a style choice - the first draft of the response-header reference was written from the code
alone and was wrong twice, and running it is what found both.

- [Issue a key and give it a budget](issue-keys-and-set-budgets.md) - the admin login dance, an
  organisation, a monthly cap, and a key that draws on it.
- [Send some of your traffic to a different model](split-traffic-between-models.md) - canary
  deploys, A/B tests and gradual migrations, which are the same mechanism with different numbers.
- [Work out what happened to a request](diagnose-a-request.md) - from a request id, or from the
  queryable record when you do not have one.

Still to write, named here so the gap is visible: adding a provider and a model, turning on
outcome learning, writing and enforcing a guardrail, and tuning the semantic cache.
