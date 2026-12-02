-- M2: access events become idempotent.
--
-- The click pipeline moves from "@Async insert" to a Kafka consumer that must tolerate redelivery, so
-- every row needs a stable business key. Existing rows get a freshly generated UUID (they were written
-- before the event id existed and cannot be re-derived); duplicates created before this migration are
-- left untouched, and the unique index only guarantees uniqueness from now on.

ALTER TABLE click_events ADD COLUMN event_id UUID;

UPDATE click_events SET event_id = gen_random_uuid() WHERE event_id IS NULL;

ALTER TABLE click_events ALTER COLUMN event_id SET NOT NULL;

CREATE UNIQUE INDEX idx_click_events_event_id ON click_events (event_id);

COMMENT ON COLUMN click_events.event_id IS 'business key of one access event; producer retries and consumer redeliveries reuse it';
