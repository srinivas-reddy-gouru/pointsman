-- V68 serving identity (trust completion, PF-AO-1, 20 Oct 2026). The dispatched deployment's tariff is the tenant
-- tariff; a provider's response id is EVIDENCE, checked against the ids its deployment accepts, never permission to
-- price another model. Two narrow additions, because no existing column can hold either honestly:
--  * models.accepted_response_models: the EXTRA exact native response ids a row accepts as its serving identity (a
--    documented alias or a dated snapshot), besides model_id, which is always accepted. Not in the capabilities JSON:
--    that map is hashed into quality evidence (RegistryDigests) and compared as generation identity
--    (GenerationControls.sameGenerationIdentity), so an edit here would invalidate evidence and refuse in-flight
--    attempts for a change that alters neither what is sent nor what is generated. Not in tags: those are labels that
--    filter /v1/models. Existing rows get the empty array: exactly model_id is accepted, the policy's exact default.
--  * provider_dispatches.reported_model: the identity the provider reported for this physical send, sanitized and
--    bounded by the gateway (a closed alphabet, at most 96 characters plus a truncation mark); NULL when it named none
--    or when the send was recorded before V68. model keeps the dispatched id.
ALTER TABLE models ADD COLUMN accepted_response_models TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE models ADD CONSTRAINT models_accepted_response_models_bound_chk
    CHECK (cardinality(accepted_response_models) <= 16);
ALTER TABLE provider_dispatches ADD COLUMN reported_model TEXT;
ALTER TABLE provider_dispatches ADD CONSTRAINT provider_dispatches_reported_model_bound_chk
    CHECK (reported_model IS NULL OR length(reported_model) <= 97);
