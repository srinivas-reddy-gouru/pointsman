# Pointsman documentation

Four kinds of page, split by the question you arrived with:

- **[Tutorial](tutorial/)** - "show me": a guided quarter hour from nothing to a routed
  request, with what you should see at every step.
- **[How-to guides](how-to/)** - "I know what I want": add a provider, give it a second key,
  issue a key with a budget, split traffic, turn on outcome learning, write a guardrail, tune
  the cache, diagnose a request. Every command in them was run against a live gateway.
- **[Reference](reference/)** - "what is the setting and its default": the configuration
  reference (generated from the file you actually edit, guarded by a test) and every response
  header with the condition it appears under.
- **[Explanation](explanation/)** - "how does it work, and why": how the router learns, how
  the cache decides, the component diagram, and the properties the machinery keeps.

The subject pages, each written for a user of the gateway:

| Page | Read it when |
|---|---|
| [auth-and-tenancy.md](auth-and-tenancy.md) | what a key is, which of the two tenancy models decides today, how they fit, and where each design lives |
| [gateway-controls.md](gateway-controls.md) | putting a cap - money, tokens, requests - on real traffic |
| [guardrails.md](guardrails.md) | deciding whether a rule is safe to turn on |
| [routing-strategies.md](routing-strategies.md) | choosing a strategy for a model group |
| [semantic-cache.md](semantic-cache.md) | deciding whether to trust cached answers |
| [multi-instance.md](multi-instance.md) | before the second gateway instance, not after |
| [security.md](security.md) | before you deploy, not after an incident |
| [benchmarks.md](benchmarks.md) | wanting the overhead numbers and their conditions |
| [known-issues.md](known-issues.md) | wondering what is broken right now |
| [operating-notes.md](operating-notes.md) | before a version bump |
| [CHANGELOG.md](CHANGELOG.md) | checking for caller-visible behaviour changes |
| [ROADMAP.md](ROADMAP.md) | wondering what is coming for the part you care about, and what is deliberately not planned |

[architecture.svg](architecture.svg) is the whole system in one look, derived from code, with
its sources named inside the file.

`project/` is the working record - design history, research, plans, process - kept because
decisions age better with their reasoning attached. It is not user documentation, and pages
above occasionally cite into it for the full reasoning behind a behaviour.
