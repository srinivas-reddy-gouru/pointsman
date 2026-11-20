-- Reject invalid registry limits on every write, including writes outside the admin API.
ALTER TABLE models ADD CONSTRAINT chk_context_limits_positive CHECK (
    (context_window IS NULL OR context_window > 0)
    AND (max_input IS NULL OR max_input > 0)
    AND (max_output IS NULL OR max_output > 0)
);
