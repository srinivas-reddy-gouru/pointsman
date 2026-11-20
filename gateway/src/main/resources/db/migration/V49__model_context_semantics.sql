-- The context window, said precisely (September 2026 review, the token-counting round).
--
-- V6 created `context_window` with the comment "max input context (tokens)" and `max_output`
-- beside it, which reads as two independent budgets. Operators populate `context_window` with the
-- number the provider advertises, which for every current model is the SHARED window that input
-- and output are drawn from together: the live deepseek-chat row holds 65536, DeepSeek's shared
-- 64k, not a separate input ceiling. The gateway then compared input alone against it. So
-- 120,000 input tokens with a 16,384 output cap passed a 128,000 "window" and the provider
-- refused what the gateway had admitted.
--
-- Three columns instead of two overloaded ones:
--
--   context_window  the SHARED budget. Input plus reserved output must fit inside it. The
--                   comment on V6 is superseded rather than the values: what operators have
--                   been entering is what this now means.
--   max_output      unchanged: the largest completion the model will produce.
--   max_input       NULL by default and deliberately NOT derived. Some providers publish a
--                   separate input ceiling below the window (GPT-5.6 Sol: 922,000 input inside a
--                   1,050,000 window); most publish none, and computing window-minus-max_output
--                   would invent a limit for every model that does not have one. NULL means no
--                   separate ceiling is known, not that none exists.
--   context_overflow  what the PROVIDER does when input plus requested output exceeds the
--                   window. REFUSE is the safe reading and the default for NULL. TRUNCATE means
--                   the provider accepts and stops generating at the boundary, which Claude 4.5
--                   and later do with their own stop reason. This is the fact that lets
--                   provider-compatible admission accept a request the gateway would otherwise
--                   refuse, so it is a declared property of the row and never inferred from the
--                   adapter: the same adapter serves models of both kinds.
ALTER TABLE models ADD COLUMN max_input INT;
ALTER TABLE models ADD COLUMN context_overflow TEXT;

ALTER TABLE models ADD CONSTRAINT models_context_overflow_known
    CHECK (context_overflow IS NULL OR context_overflow IN ('REFUSE', 'TRUNCATE'));

-- A separate input ceiling above the shared window would be nonsense, and a row that says so is
-- a typo the reader should not have to reconcile at request time.
ALTER TABLE models ADD CONSTRAINT models_max_input_within_window
    CHECK (max_input IS NULL OR context_window IS NULL OR max_input <= context_window);

COMMENT ON COLUMN models.context_window IS
    'The SHARED context budget in tokens: input plus reserved output must fit inside it together.';
COMMENT ON COLUMN models.max_input IS
    'A separate input ceiling below the shared window, where the provider publishes one. NULL means none is known; never derived.';
COMMENT ON COLUMN models.context_overflow IS
    'What the provider does when input plus requested output exceeds the window: REFUSE (default when NULL) or TRUNCATE.';
