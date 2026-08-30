-- Pipeline slice ② (S9): per-key fallback-ladder directives (docs/project/record/pipeline-requirements.md,
-- Stage 9 Config). Both nullable = the global defaults apply; the request headers
-- (X-Route-Mode / X-Route-Preference) override per request within the same closed vocabularies.

ALTER TABLE api_keys ADD COLUMN fallback_mode TEXT;
ALTER TABLE api_keys ADD CONSTRAINT chk_key_fallback_mode
    CHECK (fallback_mode IS NULL OR fallback_mode IN ('availability', 'consistency'));

ALTER TABLE api_keys ADD COLUMN route_preference TEXT;
ALTER TABLE api_keys ADD CONSTRAINT chk_key_route_preference
    CHECK (route_preference IS NULL OR route_preference IN ('fastest', 'cheapest', 'balanced'));
