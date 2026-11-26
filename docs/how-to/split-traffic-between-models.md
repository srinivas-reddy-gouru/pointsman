# Send some of your traffic to a different model

**What you get at the end:** a configured 90/10 random selection between a model you trust and one
you are evaluating, and your application code does not change - it keeps asking for one name.

This is the same mechanism as a canary deploy, an A/B test, and a gradual migration. They differ
only in the numbers you write.

Complete the [v1 installation](../tutorial/README.md) first. Both candidates must be registered, enabled, permitted for the test key and have a supported `capabilities.token_encoding`. The model IDs below are examples; replace them with your entries and verified provider settings.

## The idea

A **group** is a name your callers ask for that stands in front of several real models. When a
request arrives for the group, something has to pick one of them - and which something you choose
is the strategy.

For a rollout you want `weighted-random`: it picks at random, but loaded. A candidate with weight 9
wins about nine times in ten against one with weight 1. The randomness is the point. A rule that
sent the first ten percent of requests to the new model would give you the ten percent that arrive
first, which is not a sample of anything.

## Define the group

Groups are boot configuration. Merge this JSON into `SPRING_APPLICATION_JSON` in the bundle's `docker/.env`; keep any existing routing groups:

```dotenv
SPRING_APPLICATION_JSON='{"pointsman":{"routing":{"groups":{"chat-tier":{"strategy":"weighted-random","candidates":[{"provider":"openai","model":"gpt-4o-mini","weight":9},{"provider":"openai","model":"gpt-4o","weight":1}]}}}}}'
```

Apply it with the [v1 configuration update workflow](configure-pointsman.md#apply-a-v1-configuration-change): resolve all three profiles, pin, render, review and recreate the two replicas. A shell-only assignment is not a persistent deployment setting, and a plain restart does not load a changed rendered environment. Keep the same Compose project and journal volumes.

Check readiness and the group on both replicas before evaluating the split. A proxy health response alone can come from one ready replica.

## Send traffic to the name, not the model

```bash
curl -s localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $YOUR_KEY" \
  -H 'Content-Type: application/json' -H 'X-Cache-Control: no-store' \
  -d '{"model":"chat-tier","messages":[{"role":"user","content":"hello"}]}'
```

Your callers only ever say `chat-tier`. Changing the split is a config change on the gateway, not a
deploy of every application that calls it. That is most of the value.

## Check which model actually answered

`X-Provider-Model` on the response is the identifier the provider itself reported:

```
X-Provider-Model: gpt-4o-mini-2024-07-18
```

Use `no-store` as shown while evaluating routing so reused answers do not masquerade as fresh selections. Inspect provider-served decisions; a small sample can differ substantially from the configured ratio.

### Interpret the observed split

A small sample does not establish the configured proportions. With a 90/10 split, the probability that twenty independent choices all select the 90% model is about 12%. Verify the resolved strategy and collect a larger sample before interpreting the split. For example:

```
strategy=weighted-random chose openai:gpt-4o-mini (decisionId=5924a680-...)
```

If you want to know that the group is live rather than that the dice were kind, read that line
instead of counting. It appears once per request in the gateway log, names the strategy, and would
be absent entirely if the group had not resolved.

## What you will not see

**There is no `X-Decision-Id` header on a weighted-random group.** That header exists so a caller
can report how an answer turned out, and a random draw has nothing to learn from feedback. It
appears only when the outcome-learning router made the choice. Its absence here is correct, not a
missing feature - see [response headers](../reference/response-headers.md).

## Moving the dial

Change the stored weights and repeat the reviewed configuration update on both replicas. During a transition, replicas can serve different configuration snapshots. Preserve active-request evidence and use a maintenance plan; do not assume independent random draws remove rollout coordination requirements.

**When you want the gateway to move the dial for you** based on how the answers actually turn out
rather than on numbers you chose, that is the bandit strategy, and it is a different guide.
