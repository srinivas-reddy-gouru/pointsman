-- Prompt-cache-aware cost accounting.
--
-- WHY: every cost figure was tokens x a flat per-model rate, which is wrong for prompt-cached
-- traffic in TWO OPPOSITE DIRECTIONS. OpenAI reports cached_tokens inside prompt_tokens, so those
-- tokens were billed at the full input rate though the provider charged a fraction (OVERSTATED).
-- Anthropic reports cache reads and creations as separate top-level fields that
-- AnthropicChatModel.getDefaultUsage never folds into promptTokens, so they were billed as nothing
-- at all (UNDERSTATED, to zero) - revenue-negative on exactly the traffic caching exists for.

-- The rate pair. NULL means UNDECLARED, and undeclared prices at input_per_1k: that reproduces the
-- previous arithmetic exactly and errs by overstating, so a budget refuses early rather than late.
-- Zero would re-introduce the Anthropic defect by default.
--
-- The fallback is announced rather than silent (CachePricingObserver), because it costs TWO things:
-- accurate billing, and the router's ability to tell a heavily-cached model from an uncached one -
-- with no declared rates the two price identically and the bandit's cost component is blind.
ALTER TABLE models ADD COLUMN cache_read_per_1k  NUMERIC(18, 8);
ALTER TABLE models ADD COLUMN cache_write_per_1k NUMERIC(18, 8);

COMMENT ON COLUMN models.cache_read_per_1k IS
    'Per-1k rate for prompt tokens served from the provider cache. NULL = undeclared, priced at input_per_1k.';
COMMENT ON COLUMN models.cache_write_per_1k IS
    'Per-1k rate for prompt tokens written into the provider cache (normally a premium over input). NULL = undeclared, priced at input_per_1k.';

-- The pricing regime a row was computed under. NEW ROWS ONLY - history is deliberately NOT
-- recomputed, because recomputing a past cost from today's rates would be inventing numbers that
-- were never charged. Existing rows keep NULL, which reads as "pre-cache-aware" and is the honest
-- value: those rows were computed by a regime that could not see cached tokens.
ALTER TABLE usage_events ADD COLUMN pricing_model_version SMALLINT;

COMMENT ON COLUMN usage_events.pricing_model_version IS
    'Which pricing regime computed cost_usd. NULL = pre-cache-aware (flat rate over prompt+completion). 1 = cache-aware (uncached/read/write priced separately). Never backfilled: a past cost is what was charged, not what today would charge.';
