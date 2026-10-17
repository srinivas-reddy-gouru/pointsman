-- V65 (16 Oct 2026): what a request that names NO model gets, decided per key, and the tenant's own default model.
--
-- organizations.default_model: the tenant default for the blank-model path. A key's own default_model (V11) wins;
-- when the key sets none, the organisation's applies; when neither does, the path continues (semantic group, smart
-- tier, cheapest allowed). Like every rung of that path, it is honoured only when the model is in the key's allowed set
-- and capable of the request. NULL = no tenant default.
ALTER TABLE organizations ADD COLUMN default_model TEXT;

-- api_keys.resolution_omitted_model: the per-key override of pointsman.resolution.omitted-model. NULL = the global
-- setting; 'route' = fail safe (the blank-model path); 'refuse' = fail fast (400 model_required).
ALTER TABLE api_keys ADD COLUMN resolution_omitted_model TEXT;
ALTER TABLE api_keys ADD CONSTRAINT chk_key_omitted_model
    CHECK (resolution_omitted_model IS NULL OR resolution_omitted_model IN ('route', 'refuse'));
