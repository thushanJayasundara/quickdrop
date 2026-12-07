-- Publish order = insert order. ORDER BY created_at, id is not enough: two events of one purchase
-- order saved in the same millisecond (or with the same clock value) would be ordered by their
-- RANDOM uuid, so "Approved" could reach Kafka before "Created". A sequence is strictly increasing.
ALTER TABLE outbox ADD COLUMN seq BIGSERIAL;
DROP INDEX idx_outbox_unpublished;
CREATE INDEX idx_outbox_unpublished ON outbox (seq) WHERE published_at IS NULL;
