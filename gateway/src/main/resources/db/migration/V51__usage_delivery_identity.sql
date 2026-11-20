ALTER TABLE usage_events ADD COLUMN event_id UUID NOT NULL DEFAULT gen_random_uuid();
CREATE UNIQUE INDEX idx_usage_events_event_id ON usage_events(event_id);
